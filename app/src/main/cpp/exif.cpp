#include "exif.h"

#include <libheif/heif.h>
#include <array>
#include <cstddef>

namespace pq {
namespace {

constexpr std::array<uint8_t, 6> kExifIdentifier{'E', 'x', 'i', 'f', 0, 0};
constexpr size_t kMaxApp1Payload = 65533;
constexpr size_t kMaxHeifExifSize = 1024 * 1024;
constexpr size_t kTiffHeaderSize = 8;
constexpr size_t kEntrySize = 12;
constexpr uint32_t kShort = 3;
constexpr uint32_t kLong = 4;

uint32_t readInteger(const uint8_t* data, size_t length, bool littleEndian) {
    uint32_t value = 0;
    for (size_t i = 0; i < length; ++i) {
        value = (value << 8) | data[littleEndian ? length - 1 - i : i];
    }
    return value;
}

class ExifTiff {
public:
    ExifTiff(uint8_t* data, size_t size)
        : data_(data), size_(size), littleEndian_(data[0] == 'I') {}

    bool updateImageFields(uint32_t width, uint32_t height) {
        if ((!littleEndian_ && data_[0] != 'M') || data_[1] != data_[0] ||
            read(data_ + 2, 2) != 42) return false;

        const uint32_t root = read(data_ + 4, 4);
        uint8_t* end = ifdEnd(root);
        if (!end) return false;
        uint32_t exif = 0;
        for (uint8_t* entry = data_ + root + 2; entry < end; entry += kEntrySize) {
            switch (read(entry, 2)) {
                case 0x0100: setScalar(entry, width); break;
                case 0x0101: setScalar(entry, height); break;
                case 0x0112: setScalar(entry, 1); break;
                case 0x8769:
                    if (read(entry + 2, 2) == kLong && read(entry + 4, 4) == 1) {
                        exif = read(entry + 8, 4);
                    }
                    break;
            }
        }
        // Detach the old thumbnail in IFD1 without moving data referenced by EXIF and MakerNote.
        write(end, 4, 0);

        if (uint8_t* exifEnd = ifdEnd(exif)) {
            for (uint8_t* entry = data_ + exif + 2; entry < exifEnd; entry += kEntrySize) {
                switch (read(entry, 2)) {
                    case 0xA001: setScalar(entry, 0xFFFF); break; // The Display P3 ICC defines color.
                    case 0xA002: setScalar(entry, width); break;
                    case 0xA003: setScalar(entry, height); break;
                }
            }
        }
        return true;
    }

private:
    uint32_t read(const uint8_t* field, size_t length) const {
        return readInteger(field, length, littleEndian_);
    }

    void write(uint8_t* field, size_t length, uint32_t value) const {
        for (size_t i = 0; i < length; ++i) {
            field[littleEndian_ ? i : length - 1 - i] = static_cast<uint8_t>(value);
            value >>= 8;
        }
    }

    uint8_t* ifdEnd(uint32_t offset) const {
        constexpr size_t kIfdOverhead = 2 + 4;
        if (offset < kTiffHeaderSize || offset > size_ - kIfdOverhead) return nullptr;
        uint8_t* directory = data_ + offset;
        size_t count = read(directory, 2);
        if (count > (size_ - offset - kIfdOverhead) / kEntrySize) return nullptr;
        return directory + 2 + count * kEntrySize;
    }

    void setScalar(uint8_t* entry, uint32_t value) const {
        if (read(entry + 4, 4) != 1) return;
        switch (read(entry + 2, 2)) {
            case kShort: write(entry + 8, 2, value); break;
            case kLong: write(entry + 8, 4, value); break;
        }
    }

    uint8_t* data_;
    size_t size_;
    bool littleEndian_;
};

} // namespace

std::vector<uint8_t> readJpegExif(const heif_image_handle* image, uint32_t width, uint32_t height) {
    int count = heif_image_handle_get_number_of_metadata_blocks(image, "Exif");
    if (count <= 0) return {};
    std::vector<heif_item_id> ids(count);
    count = heif_image_handle_get_list_of_metadata_block_IDs(image, "Exif", ids.data(), count);
    for (int i = 0; i < count; ++i) {
        const size_t size = heif_image_handle_get_metadata_size(image, ids[i]);
        if (size < 4 + kTiffHeaderSize || size > kMaxHeifExifSize) continue;
        std::vector<uint8_t> item(size);
        if (heif_image_handle_get_metadata(image, ids[i], item.data()).code != heif_error_Ok) continue;
        // HEIF stores a big-endian offset measured from the end of the four-byte offset field.
        const size_t skip = readInteger(item.data(), 4, false);
        if (skip > size - 4 - kTiffHeaderSize) continue;
        const size_t tiffSize = size - 4 - skip;
        if (tiffSize > kMaxApp1Payload - kExifIdentifier.size()) continue;
        auto* tiff = item.data() + 4 + skip;
        if (!ExifTiff(tiff, tiffSize).updateImageFields(width, height)) continue;
        std::vector<uint8_t> marker(kExifIdentifier.begin(), kExifIdentifier.end());
        marker.insert(marker.end(), tiff, tiff + tiffSize);
        return marker;
    }
    return {};
}

} // namespace pq
