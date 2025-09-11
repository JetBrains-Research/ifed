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
//
////////////////////////////////////////////////////////////////////////////////

package com.google.ondevicepersonalization.federatedcompute.shuffler.taskassignment.core;

import com.google.internal.federatedcompute.v1.ForwardingInfo;
import com.google.internal.federatedcompute.v1.Resource;
import com.google.internal.federatedcompute.v1.ResourceCompressionFormat;
import com.google.ondevicepersonalization.federatedcompute.proto.EligibilityPolicyEvalSpec;
import com.google.ondevicepersonalization.federatedcompute.proto.EligibilityTaskInfo;
import com.google.internal.federatedcompute.v1.TaskAssignment;
import com.google.ondevicepersonalization.federatedcompute.proto.TaskInfo;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.CompressionUtils.CompressionFormat;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.RandomGenerator;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.AssignmentEntity;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.AssignmentId;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.BlobDescription;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.BlobManager;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.IterationEntity;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.IterationId;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** A helper class for TaskAssignmentCore. */
@Component
public class TaskAssignmentCoreHelper {

  @Autowired private RandomGenerator randomGenerator;
  @Autowired private BlobManager blobManager;

  public static EligibilityTaskInfo createEligibilityTaskInfo(
      long currentIterationId, TaskInfo taskInfo) {
    if (!taskInfo.hasTrainingInfo()) {
      return EligibilityTaskInfo.getDefaultInstance();
    }

    return EligibilityTaskInfo.newBuilder()
        .addAllEligibilityPolicies(
            taskInfo
                .getTrainingInfo()
                .getEligibilityTaskInfo()
                .getEligibilityPoliciesList()
                .stream()
                .map(policy -> loadIterationId(policy, currentIterationId))
                .toList())
        .build();
  }

  private static EligibilityPolicyEvalSpec loadIterationId(
      EligibilityPolicyEvalSpec spec, long currentIterationId) {
    if (spec.hasMinSepPolicy()) {
      return spec.toBuilder()
          .setMinSepPolicy(spec.getMinSepPolicy().toBuilder().setCurrentIndex(currentIterationId))
          .build();
    }
    return spec;
  }

  /**
   * Selects a IterationEntity from the provided set, with selection probability weighted by each
   * task's traffic weight. The traffic weight should be a whole number from 1 to 1000.
   *
   * @param iterationEntities A list containing IterationEntity objects.
   * @return An Optional containing the selected IterationEntity, or Optional.empty() if the input
   *     set is empty or contains only tasks with zero weight.
   * @throws IllegalArgumentException if any IterationEntity in the set has a null 'info' field or a
   *     null 'trafficWeight' field.
   */
  public Optional<IterationEntity> selectIterationEntity(List<IterationEntity> iterationEntities)
      throws IllegalStateException {
    if (iterationEntities.isEmpty()) {
      return Optional.empty();
    }

    if (iterationEntities.size() == 1) {
      return Optional.of(iterationEntities.iterator().next());
    }

    long totalWeight = 0;
    TreeMap<Long, IterationEntity> taskInfoByAccumulatedWeight = new TreeMap<>();
    for (IterationEntity entity : iterationEntities) {
      TaskInfo info = entity.getIterationInfo().getTaskInfo();
      totalWeight += info.getTrafficWeight();
      taskInfoByAccumulatedWeight.put(totalWeight, entity);
    }

    long rand = randomGenerator.nextLong(totalWeight) + 1;
    IterationEntity target = taskInfoByAccumulatedWeight.ceilingEntry(rand).getValue();
    return Optional.of(target);
  }

  /**
   * Creates an Optional containing a TaskAssignment object based on the provided task, iteration,
   * and assignment entities. Handles the necessary conversions and the building of the
   * TaskAssignment object.
   *
   * @param iterationEntity The IterationEntity representing the task details.
   * @param assignmentEntity The AssignmentEntity representing the assignment details.
   * @return An Optional containing the created TaskAssignment object, or an empty Optional if
   *     creation fails.
   * @throws IllegalArgumentException If any of the input entities are null.
   */
  public Optional<TaskAssignment> createTaskAssignment(
      IterationEntity iterationEntity,
      AssignmentEntity assignmentEntity,
      CompressionFormat format) {
    /*EligibilityTaskInfo eligibilityTaskInfo =
        createEligibilityTaskInfo(
            assignmentEntity.iterationId(), iterationEntity.getIterationInfo().getTaskInfo());*/
    IterationId deviceCheckpointIterationId =
        IterationId.builder()
            .populationName(assignmentEntity.populationName())
            .taskId(assignmentEntity.taskId())
            .iterationId(assignmentEntity.baseOnResultId())
            .build();
    AssignmentId assignmentId =
        AssignmentId.builder()
            .populationName(assignmentEntity.populationName())
            .taskId(assignmentEntity.taskId())
            .iterationId(assignmentEntity.iterationId())
            .attemptId(assignmentEntity.attemptId())
            .assignmentId(assignmentEntity.sessionId())
            .build();

    // todo: tmp, use real when aggregator is ready
    var forward = ForwardingInfo.newBuilder().setTargetUriPrefix("http://localhost:8083").build();
    TaskAssignment.Builder builder =
        TaskAssignment.newBuilder()
            .setAggregationDataForwardingInfo(forward)
            //.setPopulationName(assignmentEntity.populationName())
            //.setTaskId(String.valueOf(assignmentEntity.taskId()))
            .setAggregationId(String.valueOf(assignmentEntity.iterationId()))
            //.setAssignmentId(assignmentEntity.sessionId())
            .setTaskName(
                createTaskName(assignmentEntity.populationName(), assignmentEntity.taskId()))
            .setSessionId(assignmentEntity.sessionId())
            .setInitCheckpoint(
                convert(
                    blobManager.generateDownloadCheckpointDescription(
                        assignmentId, deviceCheckpointIterationId),
                    format))
            .setPlan(
                convert(
                    blobManager.generateDownloadDevicePlanDescription(assignmentEntity), format));
            //.setSelfUri(createAssignmentUri(assignmentEntity))
            //.setEligibilityTaskInfo(eligibilityTaskInfo);

    return Optional.of(builder.build());
  }

  private static String createTaskName(String populationName, long taskId) {
    return "/population/" + populationName + "/task/" + taskId;
  }

  private static Resource convert(BlobDescription blobDescription, CompressionFormat format) {
    // client and server only support gzip format for now
    return format == CompressionFormat.GZIP
        ? Resource.newBuilder()
            .setUri(blobDescription.url())
            .setCompressionFormat(ResourceCompressionFormat.RESOURCE_COMPRESSION_FORMAT_GZIP)
            .build()
        : Resource.newBuilder().setUri(blobDescription.url()).build();
  }

  private static String createAssignmentUri(AssignmentEntity entity) {
    return "/population/"
        + entity.populationName()
        + "/task/"
        + entity.taskId()
        + "/aggregation/"
        + entity.iterationId()
        + "/task-assignment/"
        + entity.sessionId();
  }
}
