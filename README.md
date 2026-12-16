# Hub UI 安卓 App

[Hub UI](https://github.com/zyang2688/hub-ui) 的安卓外壳：App 自己加入你的 [Tailscale](https://tailscale.com) 网络，在手机上打开电脑里的 Hub UI，不占用系统的 VPN。

不装这个 App 也能用：手机上装 Tailscale 官方 App，再用浏览器打开 Hub UI 就行。这个 App 适合手机上的 VPN 位置已经被别的软件占着的人。

非官方项目，和 Anthropic、Tailscale、CloudCLI 都没有关系。

## 功能

- 内置 Tailscale（tsnet），可以用网页登录，也可以用登录密钥；支持自己搭的 Headscale
- 可以和代理类 VPN 同时开：tailnet 的流量走 Wi-Fi 或移动网络，普通网页照旧走 VPN（需要 VPN 允许应用绕过，安卓 12 以上）
- 用标签页打开 tailnet 里的网页，支持上传、下载、全屏
- 可以设一个打开 App 就进的网页
- 从你自己电脑上的 Hub UI 取更新

## 要求

- 安卓 10 以上，arm64 的手机
- 电脑上装好 Hub UI，并按它的 README 里“在手机或别的电脑上用”一节设好 Tailscale

## 编译

这里不提供编译好的安装包，要自己编译。需要：

- Go（版本见 `core/go.mod`）、JDK 17、python3
- 安卓 SDK（platform 36、build-tools）和 NDK，并设好 `ANDROID_HOME`

工具不在 `PATH` 里时，可以在项目目录放一个 `env.sh` 来设，它不会进 git。

```bash
git clone https://github.com/zyang2688/hub-ui-android.git
cd hub-ui-android
./build.sh
adb install app/build/outputs/apk/debug/app-debug.apk
```

## 使用

1. 打开 App，点“连接”。不填密钥时会出现“打开网页登录”，用你的 Tailscale 账号登录。
2. 连上后进“设置”，填“Hub UI 地址”，比如 `http://my-mac:4320`。
3. 首页会出现 Hub UI 的入口。长按它，可以设成打开 App 就进。

网页右侧的小圆点是悬浮按钮，标签、菜单和回首页都在里面。

“网页列表地址”一般不用填。如果你有一个服务能给出网页列表，首页可以把它们列出来，接口见 [docs/page-list.md](docs/page-list.md)。

## 正式版和自动更新

正式版要用你自己的签名密钥。先做一把：

```bash
mkdir -p ~/.hub-ui-android
keytool -genkeypair -keystore ~/.hub-ui-android/release.jks -alias hub-ui -keyalg RSA -keysize 4096 -validity 10000
```

再写 `~/.hub-ui-android/signing.properties`：

```properties
storeFile=/完整路径/.hub-ui-android/release.jks
storePassword=……
keyAlias=hub-ui
keyPassword=……
```

备份好这两个文件。丢了就不能覆盖安装新版，只能卸载重装、重新登录。

`./build.sh publish "改了什么"` 会把版本号加一，编译正式版，放进这台电脑的 `~/.hub-ui/hub-app/`。手机每隔几小时来查一次，下好后在你离开 App 时装上。调试版和正式版签名不同，不能互相覆盖。

## 目录

| 位置 | 内容 |
|---|---|
| `core/` | Go：Tailscale 和一个只给本 App 用的本机代理 |
| `app/` | Kotlin：标签、下载、更新；首页在 `app/src/main/assets/home/index.html` |
| `build.sh` | 编译和发布 |

本机代理只听 `127.0.0.1`，密码每次启动都换。tailnet 地址只连 tailnet 里的机器。Tailscale 的日志不上传。节点密钥存在 App 的私有目录里，不参加系统备份。

## 测试

```bash
cd core && go test .
```

要在模拟器里测整个 App，可以用 `core/e2e_test.go` 起一个假的 tailnet，说明在文件里。

测过：安卓 16 的 arm64 模拟器里登录、打开 Hub UI、更新安装包；Tailscale 官方服务器只测到出现网页登录入口。这个公开版本还没有在真手机上测过。

## 许可证

[AGPL-3.0-or-later](LICENSE)。Tailscale 的代码是 BSD-3-Clause 许可。Tailscale 是 Tailscale Inc. 的商标。

## English

An Android shell for [Hub UI](https://github.com/zyang2688/hub-ui). It embeds Tailscale (tsnet), so it reaches your computer without using the system VPN slot. There are no prebuilt APKs: install Go, JDK 17, the Android SDK and NDK, set `ANDROID_HOME`, then run `./build.sh`. Unofficial; not affiliated with Anthropic, Tailscale or CloudCLI. The app's interface is in Chinese.
