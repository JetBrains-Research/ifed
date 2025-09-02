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

package com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.gcp;

import static com.google.ondevicepersonalization.federatedcompute.shuffler.common.Constants.GRADIENT_FILE;

import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.HttpMethod;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageException;
import com.google.common.base.Preconditions;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.CompressionUtils.CompressionFormat;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.AssignmentEntity;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.AssignmentId;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.BlobDescription;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.BlobManager;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.IterationEntity;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.IterationId;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.Partitioner;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.dao.TaskEntity;
import java.net.URL;
import java.security.InvalidKeyException;
import java.security.Key;
import java.security.NoSuchAlgorithmException;
import java.time.InstantSource;
import java.util.Base64;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** Google Cloud Storage Blob Manager */
@Component
public class GCSBlobManager implements BlobManager {
  private static final String CLIENT_PLAN_FILE = "client_only_plan";
  private static final String SERVER_PLAN_FILE = "server_phase";
  private static final String CHECKPOINT_FILE = "checkpoint";
  private static final String METRICS_FILE = "metrics";
  private static final String CLIENT_CHECKPOINT_FILE = "client_checkpoint";
  private static final String UPLOAD_CONTENT_TYPE_NAME = "content-type";
  private static final String UPLOAD_CONTENT_TYPE_VALUE = "application/octet-stream";
  private static final String UPLOAD_CONTENT_ENCODING_NAME = "content-encoding";
  private static final String UPLOAD_CONTENT_ENCODING_GZIP_VALUE = "gzip";
  private static final Map<String, String> EMPTY_HEADER = Collections.emptyMap();
  private static final Map<String, String> GRADIENT_HEADERS =
      Map.of(UPLOAD_CONTENT_TYPE_NAME, UPLOAD_CONTENT_TYPE_VALUE);
  private static final Map<String, String> GRADIENT_GZIP_HEADERS =
      Map.of(
          UPLOAD_CONTENT_TYPE_NAME,
          UPLOAD_CONTENT_TYPE_VALUE,
          UPLOAD_CONTENT_ENCODING_NAME,
          UPLOAD_CONTENT_ENCODING_GZIP_VALUE);

  private Storage storage;
  private GCSConfig config;
  private Partitioner partitioner;
  private String modelCdnEndpoint;
  private String modelCdnSigningKeyName;
  private String modelCdnSigningKeyValue;

  private InstantSource instantSource;

  public GCSBlobManager(
      Storage storage,
      GCSConfig config,
      Partitioner partitioner,
      InstantSource instantSource,
      Optional<String> modelCdnSigningKeyName,
      Optional<String> modelCdnSigningKeyValue,
      Optional<String> modelCdnEndpoint) {
    this.storage = storage;
    this.config = config;
    this.partitioner = partitioner;
    this.instantSource = instantSource;
    Preconditions.checkArgument(
        modelCdnEndpoint.isEmpty()
            || (modelCdnSigningKeyName.isPresent() && modelCdnSigningKeyValue.isPresent()));
    this.modelCdnEndpoint = modelCdnEndpoint.orElse(null);
    this.modelCdnSigningKeyName = modelCdnSigningKeyName.orElse(null);
    this.modelCdnSigningKeyValue = modelCdnSigningKeyValue.orElse(null);
  }

  public BlobDescription generateUploadGradientDescription(
      AssignmentEntity assignment, CompressionFormat format) {
    Map<String, String> headers =
        format == CompressionFormat.GZIP ? GRADIENT_GZIP_HEADERS : GRADIENT_HEADERS;
    String bucketName =
        String.format(
            config.gradientBucketTemplate(),
            partitioner.getDeviceGradientPartition(assignment.sessionId()));
    String objectName =
        createDeviceUploadGradientObjectName(
            assignment.populationName(),
            assignment.taskId(),
            assignment.resultId(),
            assignment.sessionId(),
            GRADIENT_FILE);
    return BlobDescription.builder()
        .host(bucketName)
        .resourceObject(objectName)
        .url(
            generateV4PutObjectSignedUrl(
                bucketName, objectName, config.uploadGradientTokenDurationInSecond(), headers))
        .headers(headers)
        .build();
  }

  public BlobDescription[] generateDownloadGradientDescriptions(IterationEntity iteration) {
    int partition = partitioner.getDeviceGradientPartitionCount();
    BlobDescription[] descriptions = new BlobDescription[partition];
    String objectName =
        createGradientUploadedDir(
            iteration.populationName(), iteration.taskId(), iteration.resultId());
    for (int i = 0; i < partition; ++i) {
      String bucketName = String.format(config.gradientBucketTemplate(), i);
      descriptions[i] =
          BlobDescription.builder()
              .host(bucketName)
              .resourceObject(objectName)
              .url(createGcsPath(bucketName, objectName))
              .headers(EMPTY_HEADER)
              .build();
    }
    return descriptions;
  }

  public BlobDescription generateUploadAggregatedGradientDescription(IterationEntity iteration) {
    return generateAggregatedGradientDescription(iteration);
  }

  public BlobDescription generateDownloadAggregatedGradientDescription(IterationEntity iteration) {
    return generateAggregatedGradientDescription(
        iteration.toBuilder().aggregationLevel(iteration.aggregationLevel() - 1).build());
  }

  private BlobDescription generateAggregatedGradientDescription(IterationEntity iteration) {
    String bucketName =
        String.format(
            config.aggregatedGradientBucketTemplate(),
            partitioner.getAggregatedResultPartition(
                iteration.populationName(),
                iteration.taskId(),
                iteration.resultId())); // current iteration's result id.
    String objectName =
        createPerIterationPathWithAggregationLevel(
            iteration.populationName(),
            iteration.taskId(),
            iteration.resultId(), // current iteration's result id.
            iteration.aggregationLevel());
    return BlobDescription.builder()
        .host(bucketName)
        .resourceObject(objectName)
        .url(createGcsPath(bucketName, objectName))
        .headers(EMPTY_HEADER)
        .build();
  }

  public BlobDescription[] generateUploadCheckpointDescriptions(IterationEntity iteration) {
    int partition = partitioner.getCheckpointStoragePartitionCount();
    BlobDescription[] descriptions = new BlobDescription[partition];
    String objectName =
        createPerIterationPath(
            iteration.populationName(),
            iteration.taskId(),
            iteration.resultId(),
            CHECKPOINT_FILE);
    for (int i = 0; i < partition; ++i) {
      String bucketName = String.format(config.modelBucketTemplate(), i);
      descriptions[i] =
          BlobDescription.builder()
              .host(bucketName)
              .resourceObject(objectName)
              .url(createGcsPath(bucketName, objectName))
              .headers(EMPTY_HEADER)
              .build();
    }

    return descriptions;
  }

  public BlobDescription[] generateUploadMetricsDescriptions(IterationEntity iteration) {
    int partitionCount = partitioner.getCheckpointStoragePartitionCount();
    BlobDescription[] descriptions = new BlobDescription[partitionCount];
    String objectName =
        createPerIterationPath(
            iteration.populationName(),
            iteration.taskId(),
            iteration.resultId(),
            METRICS_FILE);
    for (int i = 0; i < partitionCount; ++i) {
      String bucketName = String.format(config.modelBucketTemplate(), i);
      descriptions[i] =
          BlobDescription.builder()
              .host(bucketName)
              .resourceObject(objectName)
              .url(createGcsPath(bucketName, objectName))
              .headers(EMPTY_HEADER)
              .build();
    }

    return descriptions;
  }

  public BlobDescription[] generateUploadClientCheckpointDescriptions(IterationEntity iteration) {
    int partition = partitioner.getCheckpointStoragePartitionCount();
    BlobDescription[] descriptions = new BlobDescription[partition];
    String objectName =
        createClientPerIterationPath(
            iteration.populationName(),
            iteration.taskId(),
            iteration.resultId(),
            CLIENT_CHECKPOINT_FILE);
    for (int i = 0; i < partition; ++i) {
      String bucketName = String.format(config.modelBucketTemplate(), i);
      descriptions[i] =
          BlobDescription.builder()
              .host(bucketName)
              .resourceObject(objectName)
              .url(createGcsPath(bucketName, objectName))
              .headers(EMPTY_HEADER)
              .build();
    }

    return descriptions;
  }

  public BlobDescription generateDownloadCheckpointDescription(AssignmentEntity assignment) {
    return generateDownloadCheckpointDescription(
        assignment.populationName(),
        assignment.taskId(),
        assignment.baseOnResultId(),
        assignment.sessionId());
  }

  public BlobDescription generateDownloadCheckpointDescription(
      AssignmentId assignmentId, IterationId iterationId) {
    return generateDownloadCheckpointDescription(
        iterationId.populationName(),
        iterationId.taskId(),
        iterationId.iterationId(),
        assignmentId.assignmentId());
  }

  private BlobDescription generateDownloadCheckpointDescription(
      String populationName, long taskId, long iterationId, String assignmentId) {
    // TODO(b/331620532): Consider using assignmentId for the storage partition.
    String bucketName =
        String.format(
            config.modelBucketTemplate(),
            partitioner.getCheckpointStoagePartition(populationName, taskId, iterationId));
    String objectName =
        createClientPerIterationPath(populationName, taskId, iterationId, CLIENT_CHECKPOINT_FILE);
    return BlobDescription.builder()
        .host(bucketName)
        .resourceObject(objectName)
        .url(
            generateGetModelObjectSignedUrl(
                bucketName, objectName, config.downloadCheckpointTokenDurationInSecond()))
        .headers(EMPTY_HEADER)
        .build();
  }

  public BlobDescription generateDownloadCheckpointDescription(IterationEntity iteration) {
    return generateDownloadCheckpointDescription(iteration.getTrainingCheckpointIterationId());
  }

  private BlobDescription generateDownloadCheckpointDescription(IterationId iterationId) {
    String bucketName =
        String.format(
            config.modelBucketTemplate(),
            partitioner.getCheckpointStoagePartition(
                iterationId.populationName(),
                iterationId.taskId(),
                iterationId.iterationId()));
    String objectName =
        createPerIterationPath(
            iterationId.populationName(),
            iterationId.taskId(),
            iterationId.iterationId(),
            CHECKPOINT_FILE);
    return BlobDescription.builder()
        .host(bucketName)
        .resourceObject(objectName)
        .url(createGcsPath(bucketName, objectName))
        .headers(EMPTY_HEADER)
        .build();
  }

  public BlobDescription generateDownloadDevicePlanDescription(AssignmentEntity assignment) {
    String bucketName =
        String.format(
            config.modelBucketTemplate(),
            partitioner.getPlanStoagePartition(
                assignment.populationName(),
                assignment.taskId(),
                assignment.baseOnResultId())); // last iteration.
    String objectName =
        createPerTaskPath(assignment.populationName(), assignment.taskId(), CLIENT_PLAN_FILE);
    return BlobDescription.builder()
        .host(bucketName)
        .resourceObject(objectName)
        .url(
            generateGetModelObjectSignedUrl(
                bucketName, objectName, config.downloadPlanTokenDurationInSecond()))
        .headers(EMPTY_HEADER)
        .build();
  }

  public BlobDescription[] generateUploadDevicePlanDescriptions(TaskEntity task) {
    int partition = partitioner.getPlanStoragePartitionCount();
    BlobDescription[] descriptions = new BlobDescription[partition];
    String objectName =
        createPerTaskPath(task.populationName(), task.taskId(), CLIENT_PLAN_FILE);
    for (int i = 0; i < partition; ++i) {
      String bucketName = String.format(config.modelBucketTemplate(), i);
      descriptions[i] =
          BlobDescription.builder()
              .host(bucketName)
              .resourceObject(objectName)
              .url(createGcsPath(bucketName, objectName))
              .headers(EMPTY_HEADER)
              .build();
    }

    return descriptions;
  }

  public BlobDescription generateDownloadServerPlanDescription(IterationEntity iteration) {
    String bucketName =
        String.format(
            config.modelBucketTemplate(),
            partitioner.getPlanStoagePartition(
                iteration.populationName(),
                iteration.taskId(),
                iteration.baseOnResultId())); // last iteration.
    String objectName =
        createPerTaskPath(iteration.populationName(), iteration.taskId(), SERVER_PLAN_FILE);
    return BlobDescription.builder()
        .host(bucketName)
        .resourceObject(objectName)
        .url(createGcsPath(bucketName, objectName))
        .headers(EMPTY_HEADER)
        .build();
  }

  public BlobDescription[] generateUploadServerPlanDescription(TaskEntity task) {

    int partition = partitioner.getPlanStoragePartitionCount();
    BlobDescription[] descriptions = new BlobDescription[partition];
    String objectName =
        createPerTaskPath(task.populationName(), task.taskId(), SERVER_PLAN_FILE);
    for (int i = 0; i < partition; ++i) {
      String bucketName = String.format(config.modelBucketTemplate(), i);
      descriptions[i] =
          BlobDescription.builder()
              .host(bucketName)
              .resourceObject(objectName)
              .url(createGcsPath(bucketName, objectName))
              .headers(EMPTY_HEADER)
              .build();
    }

    return descriptions;
  }

  public BlobDescription getDeviceUploadedGradientFullPath(
      BlobDescription iterationFolder, String assignmentFolder) {
    validateFolderPath(iterationFolder.resourceObject());
    validateFolderPath(assignmentFolder);

    // remove the '/' at end.
    String sessionId = assignmentFolder.substring(0, assignmentFolder.length() - 1);
    String fullPath =
        createDeviceUploadGradientObjectNameFromIterationResultFolder(
            iterationFolder.resourceObject(), sessionId, GRADIENT_FILE);
    return BlobDescription.builder()
        .host(iterationFolder.host())
        .resourceObject(fullPath)
        .url(createGcsPath(iterationFolder.host(), fullPath))
        .build();
  }

  private String generateV4PutObjectSignedUrl(
      String bucketName, String objectName, long durationInSecond, Map<String, String> headers) {

    // Define Resource
    BlobInfo blobInfo = BlobInfo.newBuilder(BlobId.of(bucketName, objectName)).build();

    URL url =
        storage.signUrl(
            blobInfo,
            durationInSecond,
            TimeUnit.SECONDS,
            Storage.SignUrlOption.httpMethod(HttpMethod.PUT),
            Storage.SignUrlOption.withExtHeaders(headers),
            Storage.SignUrlOption.withV4Signature());
    return url.toString();
  }

  private String generateGetModelObjectSignedUrl(
      String bucketName, String objectName, long durationInSecond) throws StorageException {
    if (modelCdnEndpoint != null) {
      return generateGetCdnSignedUrl(
          modelCdnEndpoint,
          modelCdnSigningKeyName,
          modelCdnSigningKeyValue,
          objectName,
          durationInSecond);
    }
    return generateV4GetObjectSignedUrl(bucketName, objectName, durationInSecond);
  }

  private String generateGetCdnSignedUrl(
      String endpoint, String keyName, String keyValue, String objectName, long durationInSecond) {
    try {
      String url = String.format("https://%s/%s", endpoint, objectName);
      final long expirationTimeSeconds = (instantSource.millis() / 1000) + durationInSecond;

      String urlToSign =
          url
              + (url.contains("?") ? "&" : "?")
              + "Expires="
              + expirationTimeSeconds
              + "&KeyName="
              + keyName;

      String encoded = getSignature(Base64.getUrlDecoder().decode(keyValue), urlToSign);
      return urlToSign + "&Signature=" + encoded;
    } catch (InvalidKeyException | NoSuchAlgorithmException e) {
      throw new IllegalStateException(
          "Failed to generate CDN Signed URL for object " + objectName, e);
    }
  }

  private static String getSignature(byte[] privateKey, String input)
      throws InvalidKeyException, NoSuchAlgorithmException {

    final String algorithm = "HmacSHA1";
    final int offset = 0;
    Key key = new SecretKeySpec(privateKey, offset, privateKey.length, algorithm);
    Mac mac = Mac.getInstance(algorithm);
    mac.init(key);
    return Base64.getUrlEncoder().encodeToString(mac.doFinal(input.getBytes()));
  }

  private String generateV4GetObjectSignedUrl(
      String bucketName, String objectName, long durationInSecond) throws StorageException {

    // Define resource
    BlobInfo blobInfo = BlobInfo.newBuilder(BlobId.of(bucketName, objectName)).build();

    URL url =
        storage.signUrl(
            blobInfo, durationInSecond, TimeUnit.SECONDS, Storage.SignUrlOption.withV4Signature());

    return url.toString();
  }

  private String createGradientUploadedDir(String populationName, long taskId, long iterationId) {
    // {population_name}/{task_id}/{iteration_id-or_result_id}/{server/device}/{server-or-worker-id}/{file_name}
    // NOTE: don't add "/" at beginning other wise, the url becomes double '/' as
    // gs://bucket//us/....
    return String.format("%s/%s/%s/%s", populationName, taskId, iterationId, "d/");
  }

  private static String createPerIterationPath(
      String populationName, long taskId, long iterationId, String fileName) {
    // {population_name}/{task_id}/{iteration_id-or_result_id}/{server/device}/{server-or-worker-id}/{file_name}
    // NOTE: don't add "/" at beginning other wise, the url becomes double '/' as
    // gs://bucket//us/....
    return String.format(
        "%s/%s/%s/%s/%s/%s", populationName, taskId, iterationId, "s", "0", fileName);
  }

  private static String createPerIterationPathWithAggregationLevel(
      String populationName, long taskId, long iterationId, long aggregationLevel) {
    // {population_name}/{task_id}/{iteration_id-or_result_id}/{server/device}/{server-or-worker-id}/{aggregation-level}/{batch_id}/{file_name}
    // NOTE: don't add "/" at beginning other wise, the url becomes double '/' as
    // gs://bucket//us/....
    return String.format(
        "%s/%s/%s/%s/%s/%s/", populationName, taskId, iterationId, "s", "0", aggregationLevel);
  }

  private static String createClientPerIterationPath(
      String populationName, long taskId, long iterationId, String fileName) {
    // {population_name}/{task_id}/{iteration_id-or_result_id}/{server/device}/{server-or-worker-id}/{file_name}
    // NOTE: don't add "/" at beginning other wise, the url becomes double '/' as
    // gs://bucket//us/....
    return String.format(
        "%s/%s/%s/%s/%s/%s", populationName, taskId, iterationId, "d", "0", fileName);
  }

  private static String createGcsPath(String bucketName, String objectName) {
    return "gs://" + bucketName + "/" + objectName;
  }

  private static String createPerTaskPath(String populationName, long taskId, String fileName) {
    // {population_name}/{task_id}/{iteration_id-or_result_id}/{server/device}/{server-or-worker-id}/{file_name}
    // NOTE: don't add "/" at beginning otherwise, the url becomes double '/' as
    // gs://bucket//us/....
    return String.format("%s/%s/%s/%s/%s/%s", populationName, taskId, 0, "s", "0", fileName);
  }

  private static String createDeviceUploadGradientObjectName(
      String populationName, long taskId, long iterationId, String sessionId, String fileName) {
    // {population_name}/{task_id}/{iteration_id-or_result_id}/{server/device}/{server-or-worker-id}/{file_name}
    // NOTE: don't add "/" at beginning otherwise, the url becomes double '/' as
    // gs://bucket//us/....
    String iterationFolder =
        String.format("%s/%s/%s/%s/", populationName, taskId, iterationId, "d");
    return createDeviceUploadGradientObjectNameFromIterationResultFolder(
        iterationFolder, sessionId, fileName);
  }

  private static String createDeviceUploadGradientObjectNameFromIterationResultFolder(
      String iterationResultFolder, String sessionId, String fileName) {
    validateFolderPath(iterationResultFolder);
    return String.format("%s%s/%s", iterationResultFolder, sessionId, fileName);
  }

  private static void validateFolderPath(String folder) {
    if (!folder.endsWith("/")) {
      throw new IllegalArgumentException(
          String.format("Invalid folder (%s). folder must ends with '/'.", folder));
    }
  }
}
