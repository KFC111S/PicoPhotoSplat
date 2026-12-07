package com.jiarui.photosplat.platform

import android.content.Intent
import com.pico.spatial.ui.platform.stub.SpatialStubActivity

/** "Upload" 窗口容器的宿主 Activity。 */
class UploadContainerActivity : SpatialStubActivity() {
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == UploadPicker.REQUEST_CODE && resultCode == RESULT_OK) {
            UploadPicker.set(data?.data)
        }
    }
}
