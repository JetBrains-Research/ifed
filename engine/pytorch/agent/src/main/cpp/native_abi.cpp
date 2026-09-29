#include "training_loop.h"
#include "native_abi_config.h"
#include <torch/version.h>

extern "C" const char* pytorch_agent_abi() {
    return IFED_C_ABI;
}

extern "C" const char* pytorch_agent_torch_version() {
    return TORCH_VERSION;
}
