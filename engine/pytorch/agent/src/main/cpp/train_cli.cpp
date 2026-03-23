#include "training_loop.h"
#include <cstdio>
#include <cstdlib>

int main(int argc, char* argv[]) {
    if (argc != 6) {
        fprintf(stderr, "Usage: %s <model.pt> <config.json> <input.safetensors> <dataset.safetensors> <output.safetensors>\n", argv[0]);
        return 1;
    }

    int result = pytorch_train(argv[1], argv[2], argv[3], argv[4], argv[5]);
    if (result != 0) {
        fprintf(stderr, "%s\n", get_last_training_error());
        return 1;
    }
    return 0;
}
