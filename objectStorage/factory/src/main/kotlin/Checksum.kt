package org.jetbrains.ifed.objectStorage.factory

import kotlinx.io.bytestring.ByteString
import java.security.MessageDigest

fun ByteString.checksum(): String = MessageDigest.getInstance("SHA-256").digest().toHexString()