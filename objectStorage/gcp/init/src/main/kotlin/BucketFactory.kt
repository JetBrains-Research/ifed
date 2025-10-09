package org.jetbrains.ifed.pubsub.gcp.init

import com.google.cloud.NoCredentials
import com.google.cloud.storage.Bucket
import com.google.cloud.storage.BucketInfo
import com.google.cloud.storage.Storage
import com.google.cloud.storage.StorageOptions
import org.slf4j.LoggerFactory

class BucketFactory(projectId: String, endpoint: String) {
    companion object {
        private val log = LoggerFactory.getLogger(BucketFactory::class.java)
    }

    private val client: Storage = StorageOptions.newBuilder()
        .setHost(endpoint)
        .setProjectId(projectId)
        .setCredentials(NoCredentials.getInstance())
        .build()
        .service

    // todo: remove gcp from iface
    fun create(bucketName: String): Bucket = client.create(BucketInfo.of(bucketName)).also {
        log.info("Storage bucket created: $bucketName")
    }
}