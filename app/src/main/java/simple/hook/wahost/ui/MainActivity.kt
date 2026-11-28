package simple.hook.wahost.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 桩 Activity:模块不再有独立设置页,一切管理(插件启停、总开关、导入)
 * 都在微信内「设置 → WAHost 插件管理」弹窗里完成(SettingsInjector)。
 *
 * 本类保留仅为清单里的 MAIN+DEFAULT intent-filter 提供落点 —— 该
 * intent-filter 是包可见性的命脉(Android 11+ 下组件上无任何
 * intent-filter 的包对其他应用不可见,v13 曾因此在微信进程内取不到
 * 模块 APK 路径、DexKit 定位全灭),绝不能删;同时不带 LAUNCHER 类别,
 * 桌面无图标。万一被显式组件名拉起,也只弹一句提示随即关闭:
 * 不成页、不作入口。
 */
class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Toast.makeText(this, "WAHost 请从微信设置中打开", Toast.LENGTH_SHORT).show()
        finish()
    }
}
