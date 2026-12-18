package com.haawks.core.storage

class StorageException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)