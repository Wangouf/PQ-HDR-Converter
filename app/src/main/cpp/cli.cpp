#include "converter.h"
#include <cstdio>
#include <exception>
#include <string>

int main(int argc, char** argv) {
    if (argc != 4 && argc != 11) {
        std::fprintf(stderr, "Usage: pqhdr-cli input output jpg|jpg422|preview [EV white knee stops saturation quality gain-scale]\n");
        return 2;
    }
    const std::string format = argv[3];
    if (format != "jpg" && format != "jpg422" && format != "preview") return 2;
    try {
        pq::Settings cfg;
        if (argc == 11) {
            cfg = {std::stof(argv[4]), std::stoi(argv[5]), std::stoi(argv[6]), std::stof(argv[7]),
                   std::stoi(argv[8]), std::stoi(argv[9]), std::stoi(argv[10])};
        }
        cfg.chroma422 = format == "jpg422";
        pq::convert(argv[1], argv[2], format == "preview", cfg);
    } catch (const std::exception& e) {
        std::fprintf(stderr, "%s\n", e.what());
        return 1;
    }
}
