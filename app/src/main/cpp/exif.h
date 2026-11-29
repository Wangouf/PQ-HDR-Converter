#pragma once

#include <cstdint>
#include <vector>

struct heif_image_handle;

namespace pq {
std::vector<uint8_t> readJpegExif(const heif_image_handle* image, uint32_t width, uint32_t height);
}
