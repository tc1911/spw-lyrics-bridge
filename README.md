# spw-lyrics-bridge

Salt Player for Windows（SPW，Steam / Microsoft Store 的桌面版）创意工坊插件：把当前曲目、歌词时间轴、逐字时间、播放进度和封面推给本地的歌词显示端。

目前接了三个接收端：

| 接收端 | 协议 | 说明 |
| --- | --- | --- |
| Noctalia 的 `h465855hgg/lyrics` 插件 | 外部推送（`noctalia msg plugin ... push-state`） | bar 里的歌词组件 / 桌面歌词 |
| [Kotonoha](https://github.com/locez/kotonoha) | 外部 adapter（`POST /kotonoha/adapter`） | Wayland 桌面歌词浮层 |
| SPlayer Next | 本地 HTTP + SPlayer Next 插件（`splayer-next/spw-lyrics-bridge.js`） | 作为 SPlayer Next 的歌词来源 |

插件本身不联网，也不做歌词解析：它只读 SPW 已经解析好的歌词（本地 `.lrc`、内嵌歌词、SPW 里配的在线来源都可以），所以歌词来源和 SPW 保持一致。

插件 ID：`dev.tc191.spw.lyricsbridge`

## 环境

- Salt Player for Windows 1.20.0（Workshop API `0.1.0-dev25`）
- 构建用 JDK 25（`./gradlew plugin`）
- 接收端（按需）：
  - Noctalia + 社区插件 `h465855hgg/lyrics`
  - Kotonoha（`--port` 默认 28745）
  - SPlayer Next（仓库里的 `splayer-next/spw-lyrics-bridge.js`）

## 构建

```sh
export JAVA_HOME=/path/to/jdk-25
./gradlew plugin
```

产物在 `build/libs/plugin-dev.tc191.spw.lyricsbridge-1.1.0.spmod`。

## 安装

任选其一：

1. 在 SPW 的「设置 → 创意工坊 → 模组管理 → 导入模组」选择 `.spmod`，启用即可。
2. 手动安装：把 `.spmod` 复制到 `~/.local/share/Salt Player/workshop/plugins/`，并在同目录的 `enabled.txt` 里加一行 `dev.tc191.spw.lyricsbridge`，然后重启 SPW。

更新插件时先删掉旧的解包目录 `workshop/plugins/plugin-dev.tc191.spw.lyricsbridge-*` 再重启，否则宿主不会重新解包。

插件不申请任何 SPW 权限（不需要 `library-read`），曲目信息来自扩展点回调，封面和 MPRIS 信息通过 `playerctl` 读取。

## 接收端配置

### Noctalia lyrics 插件

把歌词来源切到 `external`，否则 Noctalia 自己也会联网抓歌词并覆盖推送：

```sh
noctalia msg config-set 'plugin_settings."h465855hgg/lyrics".lyrics_source' "'external'"
```

组件设置上：

- `text_alignment` 用 `center` / `left`；用 `right` 时 cover 或 glyph 不会显示（Noctalia 组件自身的问题）
- 想在没有封面时显示音乐图标，需要 `show_glyph = true`、`glyph = "music"`
- 封面：SPW 的 MPRIS `artUrl` 路径带空格（`Salt Player`），组件里的 `fileExists` 会失败，所以插件会把封面复制到 `~/.cache/spw-noctalia-lyrics/` 再推路径

### Kotonoha

在 `~/.config/kotonoha/config.json` 里把 `display_sources` 改成 `["adapter"]`（默认 `["mpris","cider","adapter"]`），否则 Kotonoha 自己的 MPRIS 流程会一直拿着显示所有权，adapter 的消息会被收下但不显示。改完重启 Kotonoha。

### SPlayer Next

插件会在本地起一个只监听 `127.0.0.1:28746` 的 HTTP 接口（由 SPW 插件进程提供），SPlayer Next 侧用仓库里的 JS 插件去取：

| 接口 | 返回 |
| --- | --- |
| `GET /spw/current` | `{playing, positionMs, track: {id, title, artist, album, durationMs, path}}` |
| `GET /spw/lyrics[?id=<trackId>]` | `{id, title, artist, album, durationMs, lrc, tlyric, awlyric, wordTimed}` |

- `lrc`：标准 LRC（含 `[ti:]`/`[ar:]`/`[al:]`/`[length:]`）
- `tlyric`：翻译 LRC（与 `lrc` 时间轴对应，无翻译时为空）
- `awlyric`：YRC 逐字格式（`[行start,行时长](词start,词时长,0)词…`）；没有合法逐字单元的行退化成整行一个词
- `id` 不匹配或没有曲目时返回 404

安装 JS 插件：SPlayer Next 的「设置 → 插件管理 → 本地导入」选择 `splayer-next/spw-lyrics-bridge.js`，或手动放到 `~/.config/SPlayer-Next/app-data/plugins/scripts/` 并把 manifest 写进同目录上一级的 `manifest.json`。

SPlayer Next 侧还需要开启「插件歌词优先」（设置项 `lyric.preferPluginLyric`）：默认关，此时插件只在其它歌词来源都没结果时兜底；打开后插件会与内置来源并行，命中就优先用。

## 行为说明

- **曲目 / 歌词 / 进度**：`PlaybackExtensionPoint` 的 `onBeforeLoadLyrics`（曲目变化）、`onLyricsLinesUpdated`（歌词时间轴）、`onPositionUpdated`（每秒）、`onSeekTo`、`onIsPlayingChanged`。
- **逐字时间**：
  - Noctalia：`chars` 数组，按码点展开 SPW 的 `lyricsCells`，字段与文本对不齐时整行退化（空数组，组件整行高亮）
  - Kotonoha：`words` 数组（`start`/`end`/`text`），同样要求单元文本与行文本一致，否则该行不带 `words`
  - SPlayer Next：`awlyric` 用 YRC 格式，来源同上
- **SPlayer Next 的匹配**：`splayer-next/spw-lyrics-bridge.js` 注册 `musicSearch` + `musicLyric` 两个动作。搜索时向 `/spw/current` 取当前曲目，按关键词跟标题/歌手做宽松匹配，命中才返回候选；取歌词时带 `id` 请求 `/spw/lyrics`，桥端再校验一次曲目 id
- **暂停**：插件有 1 秒定时器，无论是否在播放都会给 Kotonoha 发 `clock`。Kotonoha 的 `MediaClock` 要连续 1.5 秒没有前进且不再是 `Playing` 才判为暂停，所以暂停后会最多再前进约 1–1.5 秒才贴回正确位置，这是 Kotonoha 的设计。
- **重连**：每 10 秒重发一次完整 snapshot，Kotonoha 重启后可自动接回；Noctalia 的 `push-state` 也是全量状态。
- **封面刷新**：切歌时 SPW 的 MPRIS `artUrl` 会稍微滞后，所以除了切歌事件，`onPositionUpdated` 里也会检查 `artUrl`，变了就重新复制并推全量。

## 路径常量

都在 `LyricsBridge.kt` 顶部：

| 常量 | 默认值 |
| --- | --- |
| `NOCTALIA` | `/usr/bin/noctalia` |
| `PLAYERCTL` | `/usr/bin/playerctl` |
| `SERVICE` | `h465855hgg/lyrics:service` |
| `KOTONOHA_PORT` | `28745` |
| `HTTP_HOST` / `HTTP_PORT` | `127.0.0.1` / `28746` |

换发行版或改 Kotonoha `--port` 时改这里重新构建即可。

## 已知问题

- Noctalia 组件 `text_alignment = "right"` 时前缀（封面/图标）不渲染。
- Kotonoha 暂停后约 1–1.5 秒才停住（`STALL_GRACE`）。
- 插件自己不做任何持久化，状态在内存里，SPW 重启后靠回调重建。
- SPlayer Next 默认不开 `lyric.preferPluginLyric`，不打开时只在别的来源都没歌词才轮到插件。
- 仓库里的 `splayer-next/spw-lyrics-bridge.js` 跟桥端口 `28746` 是写死的，改端口要两边一起改。

## 许可

MIT
