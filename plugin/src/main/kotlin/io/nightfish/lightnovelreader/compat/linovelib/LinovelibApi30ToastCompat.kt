package io.nightfish.lightnovelreader.compat.linovelib

import android.os.Build
import android.widget.Toast

/**
 * 必须留在插件注解扫描前缀 `io.nightfish.lightnovelreader.plugin.linovelib.` 之外：
 * 宿主 1.2.4 AnnotationScanner 会对插件包前缀下的每个类无条件执行 loadClass()，
 * 而 Toast.Callback 仅存在于 Android 11 (API 30)+。
 */
internal fun attachApi30ToastHiddenCallback(toast: Toast, onHidden: () -> Unit) {
    if (Build.VERSION.SDK_INT >= 30) {
        toast.addCallback(object : Toast.Callback() {
            override fun onToastHidden() {
                onHidden()
            }
        })
    }
}
