package simple.hook.wahost.core

import java.io.File

/**
 * 朋友圈发送(WA PluginSnsMethod 的 uploadText / uploadTextAndPicList)。
 *
 * 路线移植 WeKit 的 WA 兼容层(JavaEngine 的 uploadText* →
 * WeMomentsApi.postText / postTextAndImages2):
 * - UploadPackHelper(朋友圈上传组装器)按 (typeFlag, null) 实例化:
 *   纯文字 typeFlag=2、图文 typeFlag=1;
 * - setContentDes(文本);图文再把每张图按 snsMediaObj 的
 *   (String 路径, int 2) 构造收集成 ArrayList 调 setUploadList
 *   (postTextAndImages2 的组装法;WeMomentsApi 另有
 *   addImageMediaObjByPath 的 postTextAndImages 旧组装法,WA 兼容层
 *   实际走的是前者,这里只移植前者);
 * - sdkId / sdkAppName 非空才调对应的 set 方法(WeKit 同款判断);
 * - commit() 返回本地 localId,打日志留证。
 *
 * 定位目标见 Targets 的朋友圈组件一组(特征串逐项注明 WeKit 出处)。
 * 同步段只做参数/文件存在性校验与定位检查,实际组装提交到
 * WAHost-Sender 线程(同其他发送类 API 的异步规矩);返回 true 表示
 * 已提交,成败看日志。**朋友圈是对外发布动作,调用方插件自行负责
 * 内容与频率,宿主不做额外拦截。**
 */
object WeChatSnsSender {

    /** 纯文字朋友圈(WA uploadText)。内容为空同步返回 false。 */
    fun uploadText(content: String, sdkId: String?, sdkAppName: String?): Boolean {
        if (content.isEmpty()) {
            Logger.w("WeChatSnsSender: uploadText 内容为空")
            return false
        }
        if (!checkBaseTargets("uploadText")) return false
        WeChatSender.runAsync("uploadText") {
            val helper = newHelper(2) ?: return@runAsync
            runCatching {
                Targets.snsSetContentDesMethod!!.invoke(helper, content)
                applySdk(helper, sdkId, sdkAppName)
                val localId = Targets.snsCommitMethod!!.invoke(helper) as? Int ?: -1
                Logger.i("WeChatSnsSender: uploadText 已提交 localId=$localId")
            }.onFailure { Logger.e("WeChatSnsSender: uploadText 失败", it) }
        }
        return true
    }

    /**
     * 图文朋友圈(WA uploadTextAndPicList)。图片列表为空、任一图片
     * 路径为空或文件不存在,同步返回 false;文本可为空(纯图动态)。
     */
    fun uploadTextAndPics(
        content: String,
        picPaths: List<String>,
        sdkId: String?,
        sdkAppName: String?
    ): Boolean {
        if (picPaths.isEmpty()) {
            Logger.w("WeChatSnsSender: uploadTextAndPicList 图片列表为空")
            return false
        }
        for (p in picPaths) {
            if (p.isEmpty() || !File(p).exists()) {
                Logger.w("WeChatSnsSender: uploadTextAndPicList 图片不存在: $p")
                return false
            }
        }
        if (!checkBaseTargets("uploadTextAndPicList")) return false
        if (Targets.snsSetUploadListMethod == null || Targets.snsMediaObjClass == null) {
            Logger.w(
                "WeChatSnsSender: uploadTextAndPicList 组件未齐 " +
                    "setUploadList=${Targets.snsSetUploadListMethod} mediaObj=${Targets.snsMediaObjClass}"
            )
            return false
        }
        WeChatSender.runAsync("uploadTextAndPicList") {
            val helper = newHelper(1) ?: return@runAsync
            runCatching {
                Targets.snsSetContentDesMethod!!.invoke(helper, content)
                val mediaCtor = Targets.snsMediaObjClass!!.declaredConstructors.firstOrNull { c ->
                    c.parameterCount == 2 &&
                        c.parameterTypes[0] == String::class.java &&
                        (c.parameterTypes[1] == Int::class.javaPrimitiveType ||
                            c.parameterTypes[1] == Integer::class.java)
                } ?: error("snsMediaObj 无 (String,int) 构造")
                mediaCtor.isAccessible = true
                val mediaList = ArrayList<Any>()
                for (p in picPaths) mediaList.add(mediaCtor.newInstance(p, 2))
                Targets.snsSetUploadListMethod!!.invoke(helper, mediaList)
                applySdk(helper, sdkId, sdkAppName)
                val localId = Targets.snsCommitMethod!!.invoke(helper) as? Int ?: -1
                Logger.i(
                    "WeChatSnsSender: uploadTextAndPicList 已提交 " +
                        "localId=$localId 图=${picPaths.size}"
                )
            }.onFailure { Logger.e("WeChatSnsSender: uploadTextAndPicList 失败", it) }
        }
        return true
    }

    /** helper 类/构造/setContentDes/commit 任一未定位即不可用(同步检查,失败打日志)。 */
    private fun checkBaseTargets(what: String): Boolean {
        val ok = Targets.snsUploadPackHelperCtor != null &&
            Targets.snsSetContentDesMethod != null &&
            Targets.snsCommitMethod != null
        if (!ok) {
            Logger.w(
                "WeChatSnsSender: $what 失败:朋友圈组件未定位 " +
                    "ctor=${Targets.snsUploadPackHelperCtor} " +
                    "setContentDes=${Targets.snsSetContentDesMethod} " +
                    "commit=${Targets.snsCommitMethod}"
            )
        }
        return ok
    }

    /** 按 (typeFlag, null) 实例化 UploadPackHelper(WeKit 实例化形态)。 */
    private fun newHelper(typeFlag: Int): Any? {
        val ctor = Targets.snsUploadPackHelperCtor ?: return null
        return runCatching { ctor.newInstance(typeFlag, null) }.getOrElse {
            Logger.e("WeChatSnsSender: UploadPackHelper 实例化失败 typeFlag=$typeFlag", it)
            null
        }
    }

    /** sdkId / sdkAppName 非空才 set(WeKit 同款);对应方法未定位时跳过并打日志。 */
    private fun applySdk(helper: Any, sdkId: String?, sdkAppName: String?) {
        if (!sdkId.isNullOrEmpty()) {
            val m = Targets.snsSetSdkIdMethod
            if (m != null) m.invoke(helper, sdkId)
            else Logger.w("WeChatSnsSender: setSdkId 未定位,忽略 sdkId")
        }
        if (!sdkAppName.isNullOrEmpty()) {
            val m = Targets.snsSetSdkAppNameMethod
            if (m != null) m.invoke(helper, sdkAppName)
            else Logger.w("WeChatSnsSender: setSdkAppName 未定位,忽略 sdkAppName")
        }
    }
}
