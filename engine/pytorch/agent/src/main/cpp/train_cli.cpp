#include "training_loop.h"
#include <cstdio>
#include <cstdlib>

int main(int argc, char* argv[]) {
    if (argc < 6 || argc > 7) {
        fprintf(stderr, "Usage: %s <model.pt> <config.json> <input.safetensors> <dataset_dir> <output.safetensors> [device]\n", argv[0]);
        return 1;
    }

    const char* device = (argc >= 7) ? argv[6] : "cpu";
    int result = pytorch_train(argv[1], argv[2], argv[3], argv[4], argv[5], device);
    if (result != 0) {
        fprintf(stderr, "%s\n", get_last_training_error());
        return 1;
    }
    return 0;
}
