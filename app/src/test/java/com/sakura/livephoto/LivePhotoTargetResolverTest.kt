package com.sakura.livephoto

import com.sakura.livephoto.core.LivePhotoOutputTarget
import com.sakura.livephoto.core.LivePhotoInputLayout
import com.sakura.livephoto.core.LivePhotoTargetResolver
import com.sakura.livephoto.core.nativeInputLayout
import org.junit.Assert.assertEquals
import org.junit.Test

class LivePhotoTargetResolverTest {
    @Test
    fun xiaomiFamilyUsesMiuiMotionPhotoTarget() {
        assertEquals(
            LivePhotoOutputTarget.XIAOMI,
            LivePhotoTargetResolver.fromManufacturer("Xiaomi")
        )
        assertEquals(
            LivePhotoOutputTarget.XIAOMI,
            LivePhotoTargetResolver.fromManufacturer("Redmi")
        )
        assertEquals(
            LivePhotoOutputTarget.XIAOMI,
            LivePhotoTargetResolver.fromManufacturer("POCO")
        )
    }

    @Test
    fun honorHuaweiAndOthersUseHybridTrailerTarget() {
        assertEquals(
            LivePhotoOutputTarget.HONOR_HUAWEI,
            LivePhotoTargetResolver.fromManufacturer("HONOR")
        )
        assertEquals(
            LivePhotoOutputTarget.HONOR_HUAWEI,
            LivePhotoTargetResolver.fromManufacturer("HUAWEI")
        )
        assertEquals(
            LivePhotoOutputTarget.HONOR_HUAWEI,
            LivePhotoTargetResolver.fromManufacturer("Google")
        )
    }

    @Test
    fun nativeLayoutMatchesSelectedDeviceBrand() {
        assertEquals(
            LivePhotoInputLayout.GOOGLE_MOTION_PHOTO,
            LivePhotoOutputTarget.XIAOMI.nativeInputLayout
        )
        assertEquals(
            LivePhotoInputLayout.HONOR_HUAWEI_TRAILER,
            LivePhotoOutputTarget.HONOR_HUAWEI.nativeInputLayout
        )
    }
}
