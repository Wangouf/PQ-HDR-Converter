#pragma once

namespace pq {
struct Settings {
    float exposure = 0;
    int referenceWhite = 203;
    int kneePercent = 40;
    float headroomStops = 3;
    int saturationPercent = 100;
    int quality = 92;
    int gainScale = 2;
    bool chroma422 = false;
    int decodeThreads = 4;
};

void convert(const char* input, const char* output, bool preview, const Settings& settings);
}
