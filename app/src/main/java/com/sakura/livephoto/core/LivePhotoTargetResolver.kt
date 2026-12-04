package com.sakura.livephoto.core

object LivePhotoTargetResolver {
    fun fromManufacturer(manufacturer: String?): LivePhotoOutputTarget {
        val value = manufacturer.orEmpty().lowercase()
        return if (
            "xiaomi" in value ||
            "redmi" in value ||
            "poco" in value
        ) {
            LivePhotoOutputTarget.XIAOMI
        } else {
            LivePhotoOutputTarget.HONOR_HUAWEI
        }
    }
}
