#include "training_loop.h"
#include <cstdio>
#include <cstdlib>

int main(int argc, char* argv[]) {
    if (argc < 6 || argc > 8) {
        fprintf(stderr, "Usage: %s <model.pt> <config.json> <input.safetensors> <dataset_dir> <output.safetensors> [device] [cache_dir]\n", argv[0]);
        return 1;
    }

    const char* device = (argc >= 7) ? argv[6] : "cpu";
    const char* cache_dir = (argc >= 8) ? argv[7] : "";
    int result = pytorch_train(argv[1], argv[2], argv[3], argv[4], argv[5], device, cache_dir);
    if (result != 0) {
        fprintf(stderr, "%s\n", get_last_training_error());
        return 1;
    }
    return 0;
}
