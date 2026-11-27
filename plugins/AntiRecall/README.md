# 消息防撤回（WAHost 附带示例插件）

WA 格式 BeanShell 插件，演示如何只用 WAHost 宿主的插件 API 实现一个完整功能。本体不内置防撤回，防撤回就是这个插件。

## 安装

把整个 `AntiRecall` 文件夹拷到手机的 `/storage/emulated/0/WAHost/plugins/` 下，重启微信（或在微信「设置 → WAHost 插件管理」里启用）。

## 工作原理

定位与拦截思路来自 [Ujhhgtg/WeKit](https://github.com/Ujhhgtg/WeKit) 的 `WeXmlParserApi` + `AntiMessageRecall`（开源实现），用插件脚本重新表达：

1. `onLoad` 里用宿主 DexKit API `findMemberList(["MicroMsg.SDK.XmlParser", "[ %s ]"])` 定位微信 SDK 的 XML 解析方法（不硬编码混淆类名；定位串与 WeKit 最新 `WeXmlParserApi` 一致）。候选可能多命中，脚本再按结构特征精选一个、命中即停：声明类在 `com.tencent.mm.sdk.platformtools` 包内、返回 `Map`、参数 `(String, String)`；
2. 用 `hookAfter` 挂钩解析完成点：若解析结果 Map 中 `.sysmsg.$type == "revokemsg"`，把该值置空——微信不再把它当撤回处理，**原消息保留**；
3. 同时用 `insertSystemMsg` 往该会话插入一条提示（行为对齐 WA 的内置防撤回：拦截 + 保留原消息 + 自定义提示）；
4. `onUnload` 里用保存的 HookHandle 逐个 `unhook`。

## 配置

插件目录 `config.prop`（首次运行后自动生成）可改：

| key | 说明 |
|---|---|
| `notice_template` | 提示模板，占位符 `$sender` = 撤回者。默认 `「$sender」尝试撤回上一条消息 (已阻止)`（WeKit 历史默认文案）。设为空字符串则只拦截、不插入提示。 |

## 已知限制（与 WA / WeKit 原生实现的差异）

- **只拦截「收到」的撤回**。自己发出消息的撤回走 NetSceneRevokeMsg 场景的 `onGYNetEnd` 回写消息行（WeKit 的 `AntiMessageRecall` 为此单独 hook 了场景构造器与 scene-end 并复刻队列收尾逻辑），该逻辑需要在 hook 里精确复刻微信的场景队列收尾，风险高，v1 插件未包含；需要时可按 WeKit 源码用宿主 `findMemberList`（锚点串为其 `REVOKE_INVOKE_MESSAGE_XML` 模板）+ `hookBefore` 自行扩展。
- **提示插入是尽力而为**：宿主 `insertSystemMsg` 直插 WCDB 的 message 表（字段组合参考 WeKit `createSimpleMsgInfoAndInsert`），个别情况下会话列表摘要不会立即刷新，进会话即可见。
- 脚本按**原版 BeanShell** 语法编写（回调用实现 `java.util.function.Consumer` 的脚本类，不用 lambda 与 `${}` 插值）——WA 官方魔改运行时支持的语法糖在本宿主 v1 不支持，见项目 README 的兼容性清单。
- XmlParser 定位依赖宿主 DexKit；微信大版本升级后特征串失效时插件会打日志「未定位到 XmlParser」并不生效，不会误伤其他功能。
