// ============================================================
// Dex 桥自测插件(WAHost POC 验证用,不提供任何实际功能)
//
// 目的:验证补丁版 BeanShell(app/libs/bsh-dexbridge.jar)经 dex 桥在
// ART 上能真正定义脚本类 —— stock 2.0b6 在真机会报
// "can't load this type of class file",本插件的类定义就是原形态。
//
// 成功判据(看 LSPosed 日志 [WAHost] 前缀):
//   DexBridgeTest: class OK          普通脚本类能定义/实例化/调方法
//   DexBridgeTest: callback class OK implements Consumer 的类能定义且回调可调用
//   DexBridgeTest: lambda OK         方言转换生成的 lambda 类能定义且可调用
// 任一项 FAIL 或插件加载失败,都说明 dex 桥在真机没通。
// 本插件不挂任何微信方法,验证完可直接删除/停用。
// ============================================================

// 普通脚本类(最纯的类生成信号)
class PlainThing {
    public String greet() { return "hi"; }
}

// 真机挂掉的原形态:脚本类 implements java.util.function.Consumer
class TestCallback implements java.util.function.Consumer {
    public String lastSeen;
    public void accept(Object o) {
        lastSeen = o == null ? null : o.toString();
    }
}

void onLoad() {
    log("DexBridgeTest: onLoad");

    try {
        PlainThing t = new PlainThing();
        if ("hi".equals(t.greet())) log("DexBridgeTest: class OK");
        else log("DexBridgeTest: class FAIL greet=" + t.greet());
    } catch (Throwable e) {
        log("DexBridgeTest: class FAIL " + e);
    }

    try {
        TestCallback cb = new TestCallback();
        cb.accept("poc");
        if ("poc".equals(cb.lastSeen)) log("DexBridgeTest: callback class OK");
        else log("DexBridgeTest: callback class FAIL lastSeen=" + cb.lastSeen);
    } catch (Throwable e) {
        log("DexBridgeTest: callback class FAIL " + e);
    }

    try {
        java.util.function.Function f = (x) -> { return x + 1; };
        Object r = f.apply(Integer.valueOf(41));
        if (Integer.valueOf(42).equals(r)) log("DexBridgeTest: lambda OK");
        else log("DexBridgeTest: lambda FAIL apply=" + r);
    } catch (Throwable e) {
        log("DexBridgeTest: lambda FAIL " + e);
    }
}
