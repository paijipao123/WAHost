// ============================================================
// 消息防撤回(WAHost 附带示例插件)
//
// 原理(定位与拦截思路来自 Ujhhgtg/WeKit 的 WeXmlParserApi + AntiMessageRecall):
// 微信收到撤回通知时,会用 SDK 的 XmlParser 解析 sysmsg XML,解析结果 Map 中
// .sysmsg.$type == "revokemsg"。本插件用宿主 DexKit API(findMemberList)
// 按特征串 "MicroMsg.SDK.XmlParser" + "[ %s ]" 定位该解析方法,hookAfter
// 在解析完成后把 $type 置空 —— 微信便不把它当撤回处理,原消息保留;
// 同时按模板往会话里插入一条系统提示(insertSystemMsg)。
//
// 多版本定位(微信 8.0.76–8.0.80,主测 8.0.80):特征串与 WeKit 最新
// WeXmlParserApi 保持一致 —— 它在 com.tencent.mm.sdk.platformtools 包内用
// usingEqStrings("MicroMsg.SDK.XmlParser", "[ %s ]") 定位单个解析方法。
// findMemberList 是包含匹配、可能多命中,故 onLoad 里按结构特征精选一个、
// 命中即停(不再全量挂钩):优先 platformtools 包内、返回 Map、参数为
// (String, String) 的方法 —— 这正是 XmlParser 解析入口的稳定签名。
//
// 全部能力只用宿主插件 API:findMemberList / hookAfter / unhook /
// insertSystemMsg / getString / putString / log / toast。
// 语法按原版 BeanShell 写(无 lambda、无 ${} 插值),与 WA 魔改运行时有差异,
// 见本目录 README.md 的兼容性说明。回调不用脚本 class 而用脚本对象
// (makeRecallCallback + return this):stock BeanShell 在 ART 上生成不了
// 任何脚本定义类,脚本对象经宿主桥 getInterface 适配成 Proxy 才可靠,
// 细节见下方回调处的注释。
// ============================================================

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

var hookHandles = new ArrayList();

// 从 replacemsg(形如:「张三」撤回了一条消息)里提取发送者名
String extractSender(String replaceMsg) {
    if (replaceMsg == null || replaceMsg.length() == 0) return "";
    int start = replaceMsg.indexOf('「');
    int end = replaceMsg.indexOf('」');
    if (start >= 0 && end > start) return replaceMsg.substring(start + 1, end);
    start = replaceMsg.indexOf('"');
    end = replaceMsg.indexOf('"', start + 1);
    if (start >= 0 && end > start) return replaceMsg.substring(start + 1, end);
    return "";
}

// 解析后回调:拦截撤回。
// 用脚本对象(bsh.This)而不是脚本 class:stock BeanShell 2.0b6 在 ART 上
// 生成不了任何脚本定义类(生成的是 JVM 字节码,ART 加载不了,报
// "can't load this type of class file";真机实测与实现什么接口无关,
// 换成无默认方法的接口同样挂)。脚本对象由宿主桥经 getInterface 适配成
// java.lang.reflect.Proxy(平台原生机制,不需要生成类)再注册给 hook。
// accept 里用到的 extractSender / getString / insertSystemMsg / log 等
// 都定义在插件顶层命名空间,本对象的嵌套命名空间会向上解析到它们。
makeRecallCallback() {
    accept(param) {
        try {
            Object resultObj = param.getResult();
            if (!(resultObj instanceof Map)) return;
            Map result = (Map) resultObj;

            Object typeObj = result.get(".sysmsg.$type");
            if (typeObj == null) return;
            if (!"revokemsg".equals(typeObj.toString())) return;

            // 只处理 sysmsg 根标签(args[1])且原文含 revokemsg 的解析
            Object[] args = param.args;
            if (args != null && args.length >= 2) {
                Object rootTag = args[1];
                Object xml = args[0];
                if (rootTag != null && !"sysmsg".equals(rootTag.toString())) return;
                if (xml != null && !xml.toString().contains("revokemsg")) return;
            }

            Object sessionObj = result.get(".sysmsg.revokemsg.session");
            Object replaceObj = result.get(".sysmsg.revokemsg.replacemsg");
            String session = sessionObj == null ? "" : sessionObj.toString();
            String replaceMsg = replaceObj == null ? "" : replaceObj.toString();

            // 核心拦截:清掉撤回类型标记,微信不会再删/改写原消息
            result.put(".sysmsg.$type", null);

            // 插入自定义提示(模板存 config.prop 的 notice_template,占位符 $sender)
            String template = getString("notice_template", "「$sender」尝试撤回上一条消息 (已阻止)");
            if (template != null && template.length() > 0 && session.length() > 0) {
                String sender = extractSender(replaceMsg);
                String text = template.replace("$sender", sender);
                insertSystemMsg(session, text, System.currentTimeMillis());
            }
            log("已拦截一条撤回: session=" + session);
        } catch (Throwable t) {
            log("防撤回回调异常: " + t);
        }
    }
    return this;
}

// 在 findMemberList 的候选里精选 XmlParser 解析入口(命中即停,只 hook 一个):
// 1) 声明类在 com.tencent.mm.sdk.platformtools 包内(WeKit 的 searchPackages 范围);
// 2) 返回类型是 Map、参数为 (String, String)(WeKit 挂钩点 result 即解析结果 Map)。
// 两条都满足的优先;只有一条满足的次之;都不满足才退回第一个候选并打日志提示。
Object pickXmlParserMethod(List members) {
    Object structural = null;
    Object inPackage = null;
    for (int i = 0; i < members.size(); i++) {
        Object member = members.get(i);
        try {
            String className = member.getDeclaringClass().getName();
            boolean pkg = className.startsWith("com.tencent.mm.sdk.platformtools");
            boolean sig = false;
            if (member instanceof java.lang.reflect.Method) {
                java.lang.reflect.Method m = (java.lang.reflect.Method) member;
                Class[] pts = m.getParameterTypes();
                sig = Map.class.isAssignableFrom(m.getReturnType())
                    && pts.length == 2
                    && pts[0] == String.class
                    && pts[1] == String.class;
            }
            if (pkg && sig) return member;
            if (sig && structural == null) structural = member;
            if (pkg && inPackage == null) inPackage = member;
        } catch (Throwable t) {
            // 反射检查失败就跳过这个候选,不中断精选
        }
    }
    if (structural != null) return structural;
    if (inPackage != null) return inPackage;
    return members.get(0);
}

void onLoad() {
    // 注意:原版 BeanShell 调不了展开形式的 varargs 方法(Arrays.asList(a, b) 会挂),
    // 故手工组 List,不用 Arrays.asList
    List feats = new ArrayList();
    feats.add("MicroMsg.SDK.XmlParser");
    feats.add("[ %s ]");
    List members = findMemberList(feats);
    if (members == null || members.size() == 0) {
        log("未定位到 XmlParser 方法,防撤回未生效");
        toast("防撤回:未定位到 XmlParser");
        return;
    }
    Object member = pickXmlParserMethod(members);
    log("XmlParser 候选 " + members.size() + " 个,精选: " + member);
    Object handle = hookAfter(member, makeRecallCallback());
    if (handle == null) {
        log("XmlParser 挂钩失败,防撤回未生效");
        toast("防撤回:挂钩失败");
        return;
    }
    hookHandles.add(handle);
    log("防撤回已生效");
}

void onUnload() {
    for (int i = 0; i < hookHandles.size(); i++) {
        unhook(hookHandles.get(i));
    }
    hookHandles.clear();
    log("防撤回已卸载");
}

void openSettings() {
    String template = getString("notice_template", "「$sender」尝试撤回上一条消息 (已阻止)");
    toast("防撤回运行中。提示模板在 config.prop 的 notice_template 修改,$sender 为撤回者");
    log("当前提示模板: " + template);
}
