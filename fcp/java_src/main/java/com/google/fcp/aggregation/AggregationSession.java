// Copyright 2024 Google LLC
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.fcp.aggregation;

import java.io.Closeable;

/** A simple wrapper around the checkpoint aggregator. */
public interface AggregationSession extends Closeable {
  /** Accumulates the list of checkpoint via nested tensor aggregators in memory. */
  void accumulate(byte[][] checkpoints);

  /** Merges the list of serialized aggregators in memory. */
  void mergeWith(byte[][] serialized);

  /** Serialized aggregator in memory to a byte[]. */
  byte[] serialize();

  /** Builds a report from the session. */
  byte[] report();
}
