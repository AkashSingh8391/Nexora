package com.nexora.core.storage

class StorageException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)