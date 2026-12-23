# hyperMUSE（PowerKeyMuse）

LSPosed 模块：小米 HyperOS 长按电源键打开 Muse App，代替超级小爱；
2.1 起双击电源键可打开在模块界面里选择的应用。

## 原理

Hook 系统框架（system_server）中快捷动作的统一分发点
`com.miui.server.input.util.ShortCutActionsUtils`，只拦截
「长按电源键 → 启动语音助手」这一个动作，改为启动 Muse
（`com.facebook.aura`）的主界面。关机菜单走另一条路径，不受影响，
继续按住约 3 秒仍会弹出。

启动失败（Muse 未安装等）时自动回退原版小爱。锁屏时启动 Muse
并请求系统弹出解锁界面，不绕过任何验证。

## 安全说明

- 无任何权限、无网络、无 shell 命令、无数据收集
- 全部源码在本目录，可逐行审查；APK 仅 17KB
- 临时停用（无需重启）：`su -c 'setprop persist.sys.powerkeymuse.enable 0'`
  恢复：`su -c 'setprop persist.sys.powerkeymuse.enable 1'`
- 回滚：LSPosed 里停用或卸载本模块，重启即可

## 安装

1. 安装 `hyperMUSE-1.2.apk`
2. LSPosed 中启用「hyperMUSE」，作用域只勾选「系统框架」
3. 设置 → 更多设置 → 快捷手势 → 长按电源键 → 唤醒小爱同学
   （部分版本在 设置 → 小爱同学 → 电源键唤醒）
4. 重启手机，长按电源键测试

双击（2.1）：打开 hyperMUSE 界面在列表里选择应用（可搜索，
清除选择=不拦截）；设置 → 快捷手势 → 双击电源键 → 任意功能
（如相机）；重启后生效。选择保存在 SharedPreferences，
Hook 经 XSharedPreferences 读取。

注意：模块 Hook 系统框架，启用前请确保 LSPosed 安全模式/救砖可用。
HyperOS 4 的内部方法名若与已知版本不同，模块会自动改用
triggerFunction 回退路径；仍不生效时看 LSPosed 日志中
`PowerKeyMuse:` 开头的记录。

## 构建

`bash build.sh`（需要 toolchain 目录下的 JDK 17、Android SDK
platform 35 / build-tools 35、Xposed API 82 jar）。
