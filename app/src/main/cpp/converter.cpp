#include "converter.h"
#include "exif.h"

#include <libheif/heif.h>
#include <ultrahdr_api.h>
#include <ultrahdr/gainmapmath.h>
#include <ultrahdr/icc.h>
#include <cstdio>
#include <jpeglib.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <csetjmp>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <future>
#include <thread>
#include <cstdint>
#include <vector>

namespace pq {
namespace {
using Bytes = std::vector<uint8_t>;

constexpr int kExtentLimit = 15000;
constexpr int64_t kPixelLimit = 68000000;
constexpr int kLookupSize = 16384;
constexpr int kRenderThreads = 4;
constexpr float kBaseExposureEv = 0.6f;
constexpr uint64_t kDefaultConcurrentDecodePixels = 8'000'000;
constexpr uint64_t kMaxConcurrentDecodePixels = 24'000'000;

template <class T, auto Release>
using Owner = std::unique_ptr<T, decltype(Release)>;
using Context = Owner<heif_context, heif_context_free>;
using Handle = Owner<heif_image_handle, heif_image_handle_release>;
using Image = Owner<heif_image, heif_image_release>;
using Profile = Owner<heif_color_profile_nclx, heif_nclx_color_profile_free>;
using DecodingOptions = Owner<heif_decoding_options, heif_decoding_options_free>;

void check(heif_error error) {
    if (error.code != heif_error_Ok) throw std::runtime_error(error.message);
}

void check(uhdr_error_info_t error) {
    if (error.error_code != UHDR_CODEC_OK) {
        throw std::runtime_error(error.has_detail ? error.detail : "Ultra HDR JPEG 编码失败");
    }
}

int ceilDiv(int value, int divisor) { return (value + divisor - 1) / divisor; }

uint8_t byte(float value) {
    return static_cast<uint8_t>(std::clamp(value + 0.5f, 0.0f, 255.0f));
}

template <class F>
std::array<float, kLookupSize + 1> lookupTable(F transform) {
    std::array<float, kLookupSize + 1> result{};
    for (int i = 0; i <= kLookupSize; ++i) result[i] = transform(float(i) / kLookupSize);
    return result;
}

float lookup(const std::array<float, kLookupSize + 1>& table, float value) {
    const float position = std::clamp(value, 0.0f, 1.0f) * kLookupSize;
    const int left = std::min(static_cast<int>(position), kLookupSize - 1);
    return table[left] + (table[left + 1] - table[left]) * (position - left);
}

const auto pqNits = lookupTable([](float value) {
    constexpr double m1 = 2610.0 / 16384.0;
    constexpr double m2 = 2523.0 / 32.0;
    constexpr double c1 = 3424.0 / 4096.0;
    constexpr double c2 = 2413.0 / 128.0;
    constexpr double c3 = 2392.0 / 128.0;
    const double p = std::pow(value, 1 / m2);
    return float(10000 * std::pow(std::max(p - c1, 0.0) / (c2 - c3 * p), 1 / m1));
});

// Display P3 uses the sRGB transfer curve with P3 primaries.
const auto displayP3Oetf = lookupTable([](float value) {
    return value <= 0.0031308f ? 12.92f * value : 1.055f * std::pow(value, 1.0f / 2.4f) - 0.055f;
});

struct ReadPlane {
    const uint8_t* values = nullptr;
    size_t stride = 0;
    int width = 0;
    int height = 0;
    int bits = 0;

    ReadPlane(const heif_image* image, heif_channel channel) {
        values = heif_image_get_plane_readonly2(image, channel, &stride);
        width = heif_image_get_width(image, channel);
        height = heif_image_get_height(image, channel);
        bits = heif_image_get_bits_per_pixel_range(image, channel);
        if (!values || width <= 0 || height <= 0 || bits < 8 || bits > 16) {
            throw std::runtime_error("无法读取 PQ 图像平面");
        }
    }

    float at(int x, int y) const {
        const uint8_t* row = values + size_t(y) * stride;
        return bits <= 8 ? row[x] : reinterpret_cast<const uint16_t*>(row)[x];
    }

    float horizontal422(int x, int y) const {
        const int left = x >> 1;
        const float first = at(left, y);
        if ((x & 1) == 0 || left + 1 == width) return first;
        return first + (at(left + 1, y) - first) * 0.5f;
    }

    float interpolated(float x, float y) const {
        x = std::clamp(x, 0.0f, float(width - 1));
        y = std::clamp(y, 0.0f, float(height - 1));
        int x0 = static_cast<int>(x), y0 = static_cast<int>(y);
        int x1 = std::min(x0 + 1, width - 1), y1 = std::min(y0 + 1, height - 1);
        float top = at(x0, y0) + (at(x1, y0) - at(x0, y0)) * (x - x0);
        float bottom = at(x0, y1) + (at(x1, y1) - at(x0, y1)) * (x - x0);
        return top + (bottom - top) * (y - y0);
    }
};

struct JpegPlanes {
    int width, height, chromaWidth, chromaHeight;
    int chromaVerticalStep;
    Bytes y, cb, cr;

    JpegPlanes(int w, int h, int verticalStep, bool color = true)
        : width(w), height(h), chromaWidth(ceilDiv(w, 2)), chromaHeight(ceilDiv(h, verticalStep)),
          chromaVerticalStep(verticalStep), y(size_t(w) * h),
          cb(color ? size_t(chromaWidth) * chromaHeight : 0), cr(cb.size()) {}
};

struct Rendered {
    JpegPlanes base;
    JpegPlanes gain;
    float maxStops;
};

struct RGB {
    float r, g, b;
};

struct ColorTransform {
    float yOffset, yRange, cOffset, cRange;
    float exposureScale, knee, maxBoost, boostStops, saturation;

    ColorTransform(int bits, bool full, const Settings& cfg) :
        yOffset(full ? 0.0f : float(16 << (bits - 8))),
        yRange(full ? float((1u << bits) - 1) : float(219 << (bits - 8))),
        cOffset(float(1u << (bits - 1))),
        cRange(full ? float((1u << bits) - 1) : float(224 << (bits - 8))),
        exposureScale(std::exp2(kBaseExposureEv + cfg.exposure) / cfg.referenceWhite),
        knee(cfg.kneePercent / 100.0f), maxBoost(std::exp2(cfg.headroomStops)), boostStops(cfg.headroomStops),
        saturation(cfg.saturationPercent / 100.0f) {}

    static float shoulder(float value, float start, float limit) {
        if (value <= start) return value;
        float room = limit - start;
        float extra = value - start;
        return start + room * extra / (extra + room);
    }

    RGB map(float lumaCode, float cbCode, float crCode, float& gainStops) const {
        const float y = (lumaCode - yOffset) / yRange;
        const float cb = (cbCode - cOffset) / cRange;
        const float cr = (crCode - cOffset) / cRange;
        const float r2020 = lookup(pqNits, y + 1.4746f * cr) * exposureScale;
        const float g2020 = lookup(pqNits, y - 0.164553f * cb - 0.571353f * cr) * exposureScale;
        const float b2020 = lookup(pqNits, y + 1.8814f * cb) * exposureScale;
        const auto p3 = ultrahdr::bt2100ToP3({{{r2020, g2020, b2020}}});
        const float r = p3.r, g = p3.g, b = p3.b;
        const float luma = std::max(0.0f, ultrahdr::p3Luminance(p3));
        const float chromaFloor = std::min({r, g, b});
        float s = saturation;
        if ((saturation > 1.0f || chromaFloor < 0.0f) && chromaFloor < luma) {
            s = std::min(saturation, luma / (luma - chromaFloor));
        }
        const RGB linear{luma + (r - luma) * s, luma + (g - luma) * s, luma + (b - luma) * s};
        const float peak = std::max({linear.r, linear.g, linear.b});
        if (peak < 1e-7f) {
            gainStops = 0;
            return {0, 0, 0};
        }
        const float hdrPeak = shoulder(peak, maxBoost * 0.75f, maxBoost);
        const float sdrPeak = shoulder(hdrPeak, knee, 1);
        gainStops = hdrPeak == sdrPeak ? 0.0f :
                std::clamp(std::log2(hdrPeak / sdrPeak), 0.0f, boostStops);
        const float factor = sdrPeak / peak;
        return {lookup(displayP3Oetf, linear.r * factor), lookup(displayP3Oetf, linear.g * factor),
                lookup(displayP3Oetf, linear.b * factor)};
    }
};

Rendered render(const heif_image* decoded, bool full, const Settings& cfg, bool preview) {
    const ReadPlane y(decoded, heif_channel_Y), cb(decoded, heif_channel_Cb), cr(decoded, heif_channel_Cr);
    auto chroma = heif_image_get_chroma_format(decoded);
    if ((chroma != heif_chroma_420 && chroma != heif_chroma_422 && chroma != heif_chroma_444) ||
        y.bits != cb.bits || y.bits != cr.bits) {
        throw std::runtime_error("该 PQ 图像的色度格式暂不支持");
    }
    const int sample = preview ? std::max(1, ceilDiv(std::max(y.width, y.height), 1100)) : 1;
    const int width = ceilDiv(y.width, sample), height = ceilDiv(y.height, sample);
    const bool horizontal422 = sample == 1 && chroma == heif_chroma_422 &&
            cb.width == ceilDiv(y.width, 2) && cr.width == cb.width &&
            cb.height == y.height && cr.height == y.height;
    const int gainScale = cfg.gainScale;
    const int verticalStep = cfg.chroma422 ? 1 : 2;
    Rendered result{JpegPlanes(width, height, verticalStep),
                    JpegPlanes(ceilDiv(width, gainScale), ceilDiv(height, gainScale), 1, false), 0};
    JpegPlanes& base = result.base;
    JpegPlanes& gain = result.gain;
    std::vector<float> stops(gain.y.size());
    const ColorTransform color(y.bits, full, cfg);
    std::array<std::future<void>, kRenderThreads> workers;
    for (int task = 0; task < kRenderThreads; ++task) {
        workers[task] = std::async(std::launch::async, [&, task] {
            for (int gy = task; gy < gain.height; gy += kRenderThreads) {
                for (int gx = 0; gx < gain.width; ++gx) {
                    float stopSum = 0;
                    int count = 0;
                    for (int dy = 0; dy < gainScale && gy * gainScale + dy < height; dy += 2) {
                        const int by = gy * gainScale + dy;
                        for (int dx = 0; dx < gainScale && gx * gainScale + dx < width; dx += 2) {
                            const int bx = gx * gainScale + dx;
                            float cbSum = 0, crSum = 0;
                            int pairCount = 0;
                            const int columns = std::min(2, width - bx);
                            auto storeChroma = [&](int row, int samples) {
                                const size_t ci = size_t(row) * base.chromaWidth + bx / 2;
                                base.cb[ci] = byte(128 + 255 * cbSum / samples);
                                base.cr[ci] = byte(128 + 255 * crSum / samples);
                            };
                            for (int j = 0; j < 2 && by + j < height; ++j) {
                                const int sy = std::min((by + j) * sample + sample / 2, y.height - 1);
                                const float cy = chroma == heif_chroma_420 ? (sy - 0.5f) * 0.5f : sy;
                                for (int i = 0; i < columns; ++i) {
                                    const int sx = std::min((bx + i) * sample + sample / 2, y.width - 1);
                                    const float cx = chroma == heif_chroma_444 ? sx : sx * 0.5f;
                                    float stop;
                                    const float cbCode = horizontal422 ? cb.horizontal422(sx, sy) :
                                            cb.interpolated(cx, cy);
                                    const float crCode = horizontal422 ? cr.horizontal422(sx, sy) :
                                            cr.interpolated(cx, cy);
                                    const RGB rgb = color.map(y.at(sx, sy), cbCode, crCode, stop);
                                    // JPEG YCbCr uses the JFIF matrix even when its RGB primaries are P3.
                                    const float value = 0.299f * rgb.r + 0.587f * rgb.g + 0.114f * rgb.b;
                                    base.y[size_t(by + j) * width + bx + i] = byte(255 * value);
                                    cbSum += (rgb.b - value) / 1.772f;
                                    crSum += (rgb.r - value) / 1.402f;
                                    stopSum += stop;
                                    ++pairCount;
                                }
                                if (verticalStep == 1) {
                                    storeChroma(by + j, columns);
                                    cbSum = crSum = 0;
                                }
                            }
                            if (verticalStep == 2) storeChroma(by / 2, pairCount);
                            count += pairCount;
                        }
                    }
                    stops[size_t(gy) * gain.width + gx] = stopSum / count;
                }
            }
        });
    }
    for (auto& worker : workers) worker.get();
    result.maxStops = std::max(0.04f, *std::max_element(stops.begin(), stops.end()));
    for (size_t i = 0; i < stops.size(); ++i) gain.y[i] = byte(255 * stops[i] / result.maxStops);
    return result;
}

struct JpegState {
    jpeg_compress_struct codec{};
    jpeg_error_mgr errors{};
    jmp_buf failure;
    unsigned char* data = nullptr;
    unsigned long size = 0;

    ~JpegState() {
        jpeg_destroy_compress(&codec);
        std::free(data);
    }
};

void jpegFailure(j_common_ptr codec) {
    auto* state = static_cast<JpegState*>(codec->client_data);
    longjmp(state->failure, 1);
}

Bytes encodeJpeg(const JpegPlanes& image, int quality, const Bytes& exif = {}) {
    const bool gray = image.cb.empty();
    auto state = std::make_unique<JpegState>();
    auto& codec = state->codec;
    codec.err = jpeg_std_error(&state->errors);
    state->errors.error_exit = jpegFailure;
    codec.client_data = state.get();
    if (setjmp(state->failure)) throw std::runtime_error("JPEG 压缩失败");
    jpeg_create_compress(&codec);
    jpeg_mem_dest(&codec, &state->data, &state->size);
    codec.image_width = image.width;
    codec.image_height = image.height;
    codec.input_components = gray ? 1 : 3;
    codec.in_color_space = gray ? JCS_GRAYSCALE : JCS_YCbCr;
    jpeg_set_defaults(&codec);
    jpeg_set_quality(&codec, quality, TRUE);
    codec.optimize_coding = TRUE;
    if (!gray) {
        codec.comp_info[0].h_samp_factor = 2;
        codec.comp_info[0].v_samp_factor = image.chromaVerticalStep;
        codec.comp_info[1].h_samp_factor = codec.comp_info[1].v_samp_factor = 1;
        codec.comp_info[2].h_samp_factor = codec.comp_info[2].v_samp_factor = 1;
        codec.raw_data_in = TRUE;
    }
    jpeg_start_compress(&codec, TRUE);
    if (!exif.empty()) {
        jpeg_write_marker(&codec, JPEG_APP0 + 1, exif.data(), exif.size());
    }
    if (!gray) {
        static const auto profile =
                ultrahdr::IccHelper::writeIccProfile(UHDR_CT_SRGB, UHDR_CG_DISPLAY_P3);
        jpeg_write_marker(&codec, JPEG_APP0 + 2,
                          static_cast<const JOCTET*>(profile->getData()), profile->getLength());
    }
    if (gray) {
        while (codec.next_scanline < codec.image_height) {
            JSAMPROW row = const_cast<JSAMPLE*>(&image.y[size_t(codec.next_scanline) * image.width]);
            jpeg_write_scanlines(&codec, &row, 1);
        }
    } else {
        const int yw = ceilDiv(image.width, 16) * 16;
        const int cw = ceilDiv(image.chromaWidth, 8) * 8;
        const int yRows = 8 * image.chromaVerticalStep;
        // libjpeg may call longjmp. Keep scanline storage on the C heap owned by libjpeg.
        auto prepare = [&](int columns, int rows) {
            return codec.mem->alloc_sarray(reinterpret_cast<j_common_ptr>(&codec), JPOOL_IMAGE, columns, rows);
        };
        JSAMPARRAY planes[] = {prepare(yw, yRows), prepare(cw, 8), prepare(cw, 8)};
        auto copyRows = [](const Bytes& src, int width, int height, int first, JSAMPARRAY rows,
                           int rowCount, int rowWidth) {
            for (int i = 0; i < rowCount; ++i) {
                const uint8_t* pixels = &src[size_t(std::min(first + i, height - 1)) * width];
                std::memcpy(rows[i], pixels, width);
                std::memset(rows[i] + width, pixels[width - 1], rowWidth - width);
            }
        };
        while (codec.next_scanline < codec.image_height) {
            int row = static_cast<int>(codec.next_scanline);
            const int chromaRow = row / image.chromaVerticalStep;
            copyRows(image.y, image.width, image.height, row, planes[0], yRows, yw);
            copyRows(image.cb, image.chromaWidth, image.chromaHeight, chromaRow, planes[1], 8, cw);
            copyRows(image.cr, image.chromaWidth, image.chromaHeight, chromaRow, planes[2], 8, cw);
            jpeg_write_raw_data(&codec, planes, yRows);
        }
    }
    jpeg_finish_compress(&codec);
    return Bytes(state->data, state->data + state->size);
}

Bytes ultraJpeg(const Rendered& rendered, const Settings& cfg, const Bytes& exif) {
    Bytes base = encodeJpeg(rendered.base, cfg.quality, exif);
    Bytes gain = encodeJpeg(rendered.gain, 96);
    auto codec = Owner<uhdr_codec_private_t, uhdr_release_encoder>(uhdr_create_encoder(), uhdr_release_encoder);
    if (!codec) throw std::runtime_error("无法初始化 Ultra HDR JPEG 编码器");
    uhdr_compressed_image_t sdr{base.data(), base.size(), base.size(), UHDR_CG_DISPLAY_P3,
                                UHDR_CT_SRGB, UHDR_CR_FULL_RANGE};
    uhdr_compressed_image_t map{gain.data(), gain.size(), gain.size(), UHDR_CG_UNSPECIFIED,
                                UHDR_CT_UNSPECIFIED, UHDR_CR_UNSPECIFIED};
    uhdr_gainmap_metadata_t meta{};
    const float maxBoost = std::exp2(rendered.maxStops);
    for (int i = 0; i < 3; ++i) {
        meta.min_content_boost[i] = 1;
        meta.max_content_boost[i] = maxBoost;
        meta.gamma[i] = 1;
    }
    meta.hdr_capacity_min = 1;
    meta.hdr_capacity_max = maxBoost;
    meta.use_base_cg = 1;
    check(uhdr_enc_set_compressed_image(codec.get(), &sdr, UHDR_BASE_IMG));
    check(uhdr_enc_set_gainmap_image(codec.get(), &map, &meta));
    check(uhdr_encode(codec.get()));
    const auto* stream = uhdr_get_encoded_stream(codec.get());
    if (!stream || !stream->data || !stream->data_sz) throw std::runtime_error("Ultra HDR JPEG 输出为空");
    auto* data = static_cast<uint8_t*>(stream->data);
    return Bytes(data, data + stream->data_sz);
}

void validate(const Settings& s) {
    if (!std::isfinite(s.exposure) || s.exposure < -4 || s.exposure > 4 ||
        s.referenceWhite < 80 || s.referenceWhite > 400 || s.kneePercent < 10 || s.kneePercent > 90 ||
        !std::isfinite(s.headroomStops) || s.headroomStops < 0.5f || s.headroomStops > 4 ||
        s.saturationPercent < 0 || s.saturationPercent > 150 || s.quality < 60 || s.quality > 100 ||
        (s.gainScale != 2 && s.gainScale != 4 && s.gainScale != 8)) {
        throw std::invalid_argument("转换参数超出范围");
    }
}

int tileDecodeThreads(const heif_image_handle* image, int requestedThreads) {
    heif_image_tiling tiling{};
    if (heif_image_handle_get_image_tiling(image, 0, &tiling).code != heif_error_Ok ||
        (tiling.num_columns <= 1 && tiling.num_rows <= 1) ||
        tiling.tile_width == 0 || tiling.tile_height == 0) return 0;

    const uint64_t tilePixels = uint64_t(tiling.tile_width) * tiling.tile_height;
    const uint64_t tileCount = uint64_t(tiling.num_columns) * tiling.num_rows;
    const uint64_t cores = std::max(1u, std::thread::hardware_concurrency());
    const uint64_t requested = std::min({uint64_t(std::max(1, requestedThreads)), cores, tileCount});
    const uint64_t pixelBudget = std::clamp(requested * uint64_t{2'000'000},
                                           kDefaultConcurrentDecodePixels, kMaxConcurrentDecodePixels);
    // Large tiles can exceed the budget on their own and must still decode serially.
    return static_cast<int>(std::max(uint64_t{1}, std::min(requested, pixelBudget / tilePixels)));
}

void validatePqProfile(const heif_color_profile_nclx* profile) {
    if (!profile ||
        profile->color_primaries != heif_color_primaries_ITU_R_BT_2020_2_and_2100_0 ||
        profile->transfer_characteristics != heif_transfer_characteristic_ITU_R_BT_2100_0_PQ ||
        profile->matrix_coefficients != heif_matrix_coefficients_ITU_R_BT_2020_2_non_constant_luminance) {
        throw std::runtime_error("请选择 BT.2020 / PQ 的佳能 HDR 照片");
    }
}

} // namespace

void convert(const char* input, const char* output, bool preview, const Settings& settings) {
    validate(settings);
    Context ctx(heif_context_alloc(), heif_context_free);
    if (!ctx) throw std::bad_alloc();
    check(heif_context_read_from_file(ctx.get(), input, nullptr));
    heif_image_handle* rawHandle = nullptr;
    check(heif_context_get_primary_image_handle(ctx.get(), &rawHandle));
    Handle handle(rawHandle, heif_image_handle_release);
    const int width = heif_image_handle_get_width(rawHandle), height = heif_image_handle_get_height(rawHandle);
    if (width < 1 || height < 1 || width > kExtentLimit || height > kExtentLimit ||
        int64_t(width) * height > kPixelLimit) {
        throw std::runtime_error("图像尺寸超出范围（最大约 6800 万像素）");
    }
    heif_context_set_max_decoding_threads(ctx.get(), tileDecodeThreads(rawHandle, settings.decodeThreads));
    heif_color_profile_nclx* rawInputProfile = nullptr;
    const auto inputProfileStatus = heif_image_handle_get_nclx_color_profile(handle.get(), &rawInputProfile);
    Profile inputProfile(rawInputProfile, heif_nclx_color_profile_free);
    DecodingOptions options(heif_decoding_options_alloc(), heif_decoding_options_free);
    if (!options) throw std::bad_alloc();
    if (inputProfileStatus.code != heif_error_Color_profile_does_not_exist) {
        check(inputProfileStatus);
        validatePqProfile(inputProfile.get());
        // With default options libheif can convert the planes to its sRGB NCLX defaults.
        options->output_image_nclx_profile = inputProfile.get();
    }

    heif_image* rawImage = nullptr;
    check(heif_decode_image(handle.get(), &rawImage, heif_colorspace_YCbCr, heif_chroma_undefined, options.get()));
    Image image(rawImage, heif_image_release);
    heif_color_profile_nclx* rawDecodedProfile = nullptr;
    check(heif_image_get_nclx_color_profile(image.get(), &rawDecodedProfile));
    Profile decodedProfile(rawDecodedProfile, heif_nclx_color_profile_free);
    validatePqProfile(decodedProfile.get());
    Rendered rendered = render(image.get(), decodedProfile->full_range_flag != 0, settings, preview);
    const Bytes exif = preview ? Bytes{} :
            readJpegExif(handle.get(), rendered.base.width, rendered.base.height);
    image.reset();
    handle.reset();
    ctx.reset();

    Bytes encoded = preview ? encodeJpeg(rendered.base, 89) : ultraJpeg(rendered, settings, exif);
    auto close = [](FILE* stream) { std::fclose(stream); };
    std::unique_ptr<FILE, decltype(close)> file(std::fopen(output, "wb"), close);
    if (!file) throw std::runtime_error("无法打开输出文件");
    if (std::fwrite(encoded.data(), 1, encoded.size(), file.get()) != encoded.size() ||
        std::fclose(file.release()) != 0) throw std::runtime_error("写入输出文件失败");
}
}
