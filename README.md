# 本地听 LocalMusic

一个只播放**本地音乐**的安卓播放器，界面按参考视频做（大封面、歌名/标签/艺人、
收藏行、进度条、底部圆形播放键、左侧模式抽屉、底部播放列表抽屉），
在线和社交相关的东西全部去掉：没有在线曲库、没有发现页、没有评论/分享/关注、
没有会员。唯一的联网用途是**从 GitHub Releases 检查更新**。

## 功能

- 自动扫描手机媒体库里的音乐（需授权「读取音乐」），也可手动导入音频文件
- 上滑下一首 / 下滑上一首，点封面播放暂停，双击封面收藏
- 歌曲库（搜索、按歌名/艺人/添加时间/时长排序）、我喜欢、最近播放
- 模式抽屉：默认（全部）、熟悉（收藏+最近）、新鲜（很久没听的）、
  顺序/随机/单曲循环、助眠定时
- 播放队列抽屉、下一首播放、从队列移除
- 后台播放 + 通知栏/锁屏控制、耳机拔出自动暂停、音频焦点处理
- 定时关闭、断点续播（记住队列和进度）
- **在线更新**：打开 App 自动检查 GitHub Releases，有新版弹窗下载安装

## 在线更新怎么接上（一次性）

1. 在 GitHub 新建一个仓库（公开仓库即可，App 不需要登录就能查 Release），
   把本目录推上去。
2. 仓库 → Settings → Secrets and variables → Actions，添加 4 个 Secret：
   - `ANDROID_KEYSTORE_BASE64`：签名文件 `release.keystore` 的 base64
     （`base64 -w0 release.keystore` 的输出）
   - `ANDROID_KEYSTORE_PASSWORD`：keystore 密码
   - `ANDROID_KEY_ALIAS`：`localmusic`
   - `ANDROID_KEY_PASSWORD`：key 密码（与 keystore 密码相同）
3. 手机上打开 App → 我的 → 在线更新，填仓库 `用户名/仓库名`，保存。
   （从 GitHub Actions 构建的版本会自动把仓库名写进 App，这步只需在第一版做一次。）

> ⚠️ 签名文件和密码千万别提交到仓库、别弄丢。安卓只允许用**同一把签名**
> 的新版覆盖安装，签名丢了就只能卸载重装。`.gitignore` 已排除 `*.keystore`。

## 发布新版本

改完代码后打个 tag 推上去，剩下的全自动：

```bash
git tag v1.0.1
git push origin v1.0.1
```

GitHub Actions 会构建、签名并创建 Release（附 APK）。
用户手机上的 App 下次打开时（或点「检查更新」）就会弹窗提示更新，
点「立即更新」下载完会打开系统安装器确认安装（安卓不允许静默安装）。
版本号取自 tag，versionCode 自动推导（1.0.1 → 10001），不用手改。

## 本地构建

只需要 JDK 17 + Android SDK（build-tools + platform），没有 Gradle、
没有任何第三方依赖：

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
bash build.sh            # 产物 dist/LocalMusic-v<版本>.apk
```

正式签名：设置 `KEYSTORE_PATH / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD`
环境变量；不设置则用临时 debug 签名（只能自己装着玩，不能覆盖正式版）。

## 结构

```
app/src/com/xuetong/localmusic/
  MainActivity.java       界面（播放页/歌曲库/模式抽屉/队列/设置）
  PlayerService.java      后台播放、通知、锁屏控制
  Library.java            扫描本地音乐、导入文件、封面
  UpdateManager.java      GitHub Releases 检查/下载/安装更新
  UpdateFileProvider.java 把下载的 APK 交给系统安装器
  Prefs.java / Song.java  本地状态与数据模型
build.sh                  一键构建（aapt2 + javac + d8 + apksigner）
.github/workflows/release.yml  打 tag 自动发布
```

包名 `com.xuetong.localmusic`，最低安卓 8.0（API 26），目标 API 34。
