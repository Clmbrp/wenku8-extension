# 轻小说文库 · Mihon 插件

独立第三方插件，插件版本 1.6.3。仅分发轻小说文库。支持搜索、标签筛选、云书架和图文阅读。

## 1.6.3 更新内容

- 修复连续阅读时同一段文字跨图片后行距变大的问题，保留原有段落空行。
- 调整字号预设，深色模式默认跟随 Mihon。升级时保留已保存的阅读设置。
- 插件列表显示「Wenku8」，图源列表仍显示「轻小说文库」。在插件列表中搜索中英文名均可找到。
- 更新圆角图标，去掉右侧和底部的蓝边，改善放大后的清晰度。

| 字号 | 小号 | 标准（默认） | 大号 | 自定义整数范围 |
| --- | ---: | ---: | ---: | ---: |
| 正文 | 55 px | 65 px | 75 px | 30–90 px |
| 标题 | 55 px | 75 px | 90 px | 35–100 px |

若想使用新版默认值，请在图源设置中选择「恢复默认阅读样式」，这也会重置间距和配色。要让已读章节重新排版，请先退出阅读器，再点击「应用到已读章节」。已下载的章节需要重新下载才能更新排版。

## 安装

发布到 GitHub 的 `main` 分支后，在 Mihon 的插件仓库管理页添加以下地址，刷新插件列表，搜索「轻小说文库」。

```text
https://raw.githubusercontent.com/Clmbrp/wenku8-extension/main/index.min.json
```

也可前往 [GitHub Releases](https://github.com/Clmbrp/wenku8-extension/releases/latest)，在 Assets 中选择 APK 安装。最低系统为 Android 8.0。插件标记为混合内容，列表可见性受宿主内容偏好影响。

首次从测试签名切换时，请先备份书架，卸载旧版轻小说文库插件，保留 Mihon，然后安装正式包。包名和图源 ID 保持不变。正式签名证书 SHA-256 为

```text
42d17314967864dfe2e7ee44a5431019d168c2e44d085a85a2e909dbd6748ebb
```

## 使用

在来源的 WebView 完成原站登录。筛选时勾选「云书架」即可在收藏内按标签或书名查找。云书架写入默认关闭，启用后仍需逐次确认。

## 构建与分发

当前 APK 为 1.6.3（106003）。1.6 是 Mihon 接口版本，后续更新递增模块的 versionCode。如需重新生成各密度图标，安装 ImageMagick、Potrace 和 librsvg（rsvg-convert）后运行 `bash scripts/generate_icons.sh`。

发布者需妥善离线备份根目录的 signingkey.jks 和 keystore.properties，禁止上传。需要 Android SDK Build Tools 37.0.0、Python 3 和项目 Gradle 环境。

```sh
./gradlew :src:zh:wenku8:testDebugUnitTest :src:zh:wenku8:assembleRelease
python3 scripts/package_repo.py
```

脚本核对签名、包名、来源 ID 和版本后生成 build/wenku8-v1.6.3.zip。在 main 分支替换 APK 和图标，更新 repo.json 后运行 python3 scripts/gen-index.py 重新生成全部索引。发布后核对公网索引、图标、APK 签名，并用正式版 Mihon 测试添加仓库、安装、搜索、阅读和升级。

## 来源与许可

项目基于 Tachiyomi / Keiyoushi 扩展框架，详见 [LICENSE](LICENSE) 和 [NOTICE](NOTICE)。站点图标取自 [Google 缓存](https://www.google.com/s2/favicons?domain=www.wenku8.net&sz=128)，与 [DuckDuckGo 缓存](https://icons.duckduckgo.com/ip3/www.wenku8.net.ico) 的图案一致。项目与 Mihon 及文库网站无官方关联。
