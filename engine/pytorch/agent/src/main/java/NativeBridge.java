package org.jetbrains.ifed.engine.pytorch.agent;

import java.util.function.Consumer;

final class NativeBridge {
  private NativeBridge() {}

  static native String abi();
  static native String torchVersion();
  static native String train(String modelPath, String configPath, String inputStatePath,
                             String datasetDir, String outputStatePath, String device,
                             boolean allowCpuFallback, Consumer<String> observer);
  static native String failureContext();
  static native String warnings();
  static native String gpuDevice();
  static native String gpuDeviceName();
}
