# bsh-dexbridge:让 BeanShell 在 ART 上能定义脚本类

## 为什么

stock BeanShell 2.0b6 定义脚本类(`class X implements ...`、方言转换生成的
lambda 类等)的最后一步,是把 ASM 生成的 JVM 字节码喂给
`ClassLoader.defineClass`。Android 的 ART 只认 dex,拒绝 JVM 字节码,
真机报 `can't load this type of class file` —— 与实现什么接口无关,
**任何**脚本定义类都挂。这是 WA 插件生态必须魔改 BeanShell 的原因。

## 补丁(只有一处拦截点)

生成类链路:`ClassGeneratorImpl` → `ClassGeneratorUtil`(ASM 出 JVM byte[])
→ `bsh.classpath.ClassManagerImpl.defineClass(String, byte[])` → 类路径注册
→ `DiscreteFilesClassLoader` 里 `ClassLoader.defineClass` ✗。

补丁改 `ClassManagerImpl.defineClass` 的开头(+22 行,见
`ClassManagerImpl.patch`):若 `bsh.classpath.DexBridge`(本目录
`DexBridge.java`,新增文件)注册了 handler,就把 `(类名, 字节码, 解释器的
外部类加载器)` 交给 handler 并直接返回其结果;handler 抛错则包装成
`InterpreterError` 按 bsh 原有错误路径抛出。**未注册 handler 时与 stock
行为完全一致**(桌面 JVM 测试台即走原路径,回归 65/65 不受影响)。

## 宿主侧(不在本目录,在 app 源码)

`app/src/main/java/simple/hook/wahost/plugin/DexClassBridge.kt`:

- 用 `com.jakewharton.android.repackaged:dalvik-dx`(Gradle 依赖)把单个
  class 的字节转 dex:引用只按符号记录、不要求可解析(库引用语义),
  故生成类引用微信类/其它生成类都没问题;
- 每个生成类独占一个 `dalvik.system.InMemoryDexClassLoader`(API 26+,
  工程 minSdk 26),parent = 该插件的 CompositeClassLoader;
- 每插件一个聚合加载器作为组合加载器的委托,只答生成类名字 —— 生成类
  互相引用/继承、bsh 按名回查,都经它命中,且类只在一处定义、标识稳定;
- 转换/加载失败打 `[WAHost] [E] DexClassBridge: ...` 明确日志。

## 产物与重建

产物:`app/libs/bsh-dexbridge.jar`(stock 2.0b6 二进制 jar 为底包,
只替换 `ClassManagerImpl.class` 并新增 `DexBridge*.class` 两个文件 ——
不需要全量编译 bsh 源码,其 parser 为 JavaCC 生成物、官方 sources jar
不含)。重建:

```sh
JAVA_HOME=<jdk17> sh tools/bsh-dexbridge/build.sh
```

BeanShell 本体为 Apache-2.0,补丁部分同协议随本仓库发布。

## 验证状态

- 桌面:补丁 jar 无 handler 时 Harness 方言回归 65/65、AntiRecall 代理版
  端到端通过(与 stock 同条件对照一致);注册桌面替身 handler 后,
  `implements java.util.function.Consumer` 的脚本类、脚本类继承、方言
  lambda 生成类均经桥定义成功,dx 转换产物逐个断言 dex 魔数与类描述符。
- 待真机:InMemoryDexClassLoader 实际加载环节桌面测不了,用
  `plugins/DexBridgeTest/` 自测插件验证(日志三项 OK 为准)。
