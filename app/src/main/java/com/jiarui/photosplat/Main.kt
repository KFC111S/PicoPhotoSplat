package com.jiarui.photosplat

import com.jiarui.photosplat.content.BrowserPage
import com.jiarui.photosplat.content.GalleryPage
import com.jiarui.photosplat.content.ModelStagePage
import com.jiarui.photosplat.content.UploadPage
import com.jiarui.photosplat.data.SplatCatalog
import com.jiarui.photosplat.platform.BrowserContainerActivity
import com.jiarui.photosplat.platform.UploadContainerActivity
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Form
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.platform.LengthUnit

fun mainApp(scope: SpatialAppScope) =
    with(scope) {
        // 默认窗口：画廊页面。
        DefaultWindowContainer {
            PicoTheme {
                GalleryPage()
            }
        }

        // 浏览器窗口：PC 版网页 + OK 手势截帧。
        WindowContainer(
            id = SplatCatalog.BROWSER_CONTAINER_ID,
            form = Form.Planar,
            defaultSize = WindowContainerSize(1.3f, 0.85f, 1.3f, LengthUnit.Meters),
            targetActivity = BrowserContainerActivity::class.java,
        ) {
            PicoTheme {
                BrowserPage()
            }
        }

        // 上传/生成窗口：照片 -> SHARP 重建 -> 模型 Stage。
        WindowContainer(
            id = SplatCatalog.UPLOAD_CONTAINER_ID,
            form = Form.Planar,
            defaultSize = WindowContainerSize(1.2f, 0.9f, 1.2f, LengthUnit.Meters),
            targetActivity = UploadContainerActivity::class.java,
        ) {
            PicoTheme {
                UploadPage()
            }
        }

        // 空白 Stage：浏览器打开时进入 Full Space，手部追踪（OK 手势）才有数据。
        Stage(id = SplatCatalog.AMBIENT_STAGE_ID) {
            PicoTheme { }
        }

        // 模型查看 Stage：无边界，模型直接悬浮在空间里。
        Stage(id = SplatCatalog.STAGE_ID) {
            PicoTheme {
                ModelStagePage(bundle)
            }
        }
    }
