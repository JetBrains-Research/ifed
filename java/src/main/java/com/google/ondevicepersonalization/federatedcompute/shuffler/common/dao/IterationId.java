// Copyright 2023 Google LLC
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
//
////////////////////////////////////////////////////////////////////////////////

package com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao;


import com.google.common.base.Preconditions;
import org.immutables.value.Value;

/** Iteration identifier (Immutables) */
@Value.Immutable
public interface IterationId {
  String populationName();
  long taskId();
  long iterationId();
  long attemptId();

  default String toStringId() {
    return populationName() + "/" + taskId() + "/" + iterationId() + "/" + attemptId();
  }

  static IterationId fromString(String iterationIdStr) {
    String[] iterArr = iterationIdStr.split("/");
    try {
      Preconditions.checkArgument(iterArr.length == 4 && !iterArr[0].isEmpty());
      return ImmutableIterationId.builder()
          .populationName(iterArr[0])
          .taskId(Long.parseLong(iterArr[1]))
          .iterationId(Long.parseLong(iterArr[2]))
          .attemptId(Long.parseLong(iterArr[3]))
          .build();
    } catch (Exception e) {
      throw new IllegalArgumentException(
          "Failed to convert string " + iterationIdStr + " to IterationId.", e);
    }
  }

  static ImmutableIterationId.Builder builder() {
    return ImmutableIterationId.builder();
  }
}
