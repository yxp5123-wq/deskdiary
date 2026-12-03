# 构建 Android APK

在 Linux x86-64 上执行以下命令。准备脚本安装 Android API 28、兼容的构建工具和 Java 17，下载物会校验哈希。

```bash
bash android/prepare-android-sdk.sh
bash android/build-apk.sh
```

默认产物为 `android/build/artifacts/deskdiary-unsigned.apk`。维护者使用自己的 Android 签名材料签名后安装。也可使用 GitHub 发布页已经签名的包。

应用包名为 `app.deskdiary.android`。每台手机在「后台设置」中填写自己的服务器地址。录音、队列和日报保存在应用私有目录。
