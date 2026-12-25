# spw-lyrics-bridge

本地歌词 hub：接住各个歌词提供方（Salt Player for Windows 的插件、SPlayer Next 等）的曲目 / 歌词 / 进度，选出一个当前活跃的提供方，再转发给各个歌词显示端（Noctalia 的 lyrics 组件、Kotonoha 等）。

```
SPW 插件 (Kotlin) ─┐
                   ├─ POST /ingest/<provider> ─▶ lyrics_hub.py ─▶ Noctalia lyrics 插件（noctalia msg push-state）
SPlayer Next（轮询）┘                                │
                                                    └▶ Kotonoha（POST /kotonoha/adapter：snapshot / clock）
```

- `hub/lyrics_hub.py`：中间层，Python 3 标准库实现，不引第三方依赖
- `src/`：Salt Player for Windows（SPW）创意工坊插件，作为提供方只往 hub 上报
- 其他提供方：SPlayer Next 由 hub 轮询它的 External API（默认 `127.0.0.1:14558`，需要在 SPlayer Next 设置里打开 External API）

插件 ID：`dev.tc191.spw.lyricsbridge`

## 环境

- Python 3（跑 hub）
- Salt Player for Windows 1.20.0（Workshop API `0.1.0-dev25`），构建用 JDK 25
- 接收端（按需）：
  - Noctalia + 社区插件 `h465855hgg/lyrics`
  - Kotonoha（`--port` 默认 28745）
- 提供方：SPlayer Next（External API）

## 运行 hub

```sh
python3 hub/lyrics_hub.py
```

或者用仓库里的 systemd 用户服务（按实际情况改 `ExecStart` 路径）：

```sh
cp hub/lyrics-hub.service ~/.config/systemd/user/
systemctl --user enable --now lyrics-hub.service
```

常用环境变量：

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `LYRICS_HUB_PORT` | `28747` | hub 监听端口（只绑 `127.0.0.1`） |
| `LYRICS_HUB_PRIORITY` | `spw,splayernext` | 多个提供方同时在播时的优先级（逗号分隔） |
| `LYRICS_HUB_STALE` | `15` | 多少秒没更新就把提供方当离线 |
| `LYRICS_HUB_SPLAYER` | `1` | 设为 `0` 关掉 SPlayer Next 轮询 |
| `LYRICS_HUB_SPLAYER_URL` | `http://127.0.0.1:14558` | SPlayer Next External API 地址 |
| `LYRICS_HUB_NOCTALIA` | `/usr/bin/noctalia` | noctalia 命令路径 |
| `LYRICS_HUB_NOCTALIA_SERVICE` | `h465855hgg/lyrics:service` | Noctalia lyrics 插件的 service 入口 |
| `LYRICS_HUB_KOTONOHA_PORT` | `28745` | Kotonoha adapter 端口 |
| `LYRICS_HUB_CLOCK_INTERVAL` | `1.0` | 时钟更新间隔（秒） |
| `LYRICS_HUB_FULL_REFRESH` | `10.0` | 每隔多少秒重发一次全量状态 |

调试：`curl http://127.0.0.1:28747/status` 能看到当前活跃的提供方和每个提供方的状态。

## 提供方协议（provider → hub）

`POST http://127.0.0.1:28747/ingest/<provider>`，body 是 JSON。提供方可以只发变化的部分：

- 时钟：`{"playing": true, "positionMs": 12345}`
- 全量：`{"playing": ..., "positionMs": ..., "track": {...}, "cover": "/path/to/cover.png", "lines": [...]}`

`track` 字段：`id`、`title`、`artist`、`album`、`durationMs`、`path`（可选）。
`lines` 每行：`startMs`、`endMs`、`text`、`translation`（可空）、`words`（可空，`[{"startMs","endMs","text"}]`）。
不带 `lines` 的请求不会动已有歌词；带 `lines`（包括 `[]`）就整份替换。

## 提供方接入

### SPW 插件

```sh
export JAVA_HOME=/path/to/jdk-25
./gradlew plugin
```

产物 `build/libs/plugin-dev.tc191.spw.lyricsbridge-1.2.0.spmod`，安装到 SPW：

1. 「设置 → 创意工坊 → 模组管理 → 导入模组」选 `.spmod`；或
2. 复制到 `~/.local/share/Salt Player/workshop/plugins/`，并在同目录 `enabled.txt` 里加一行 `dev.tc191.spw.lyricsbridge`，然后重启 SPW

更新时先删掉旧的解包目录 `workshop/plugins/plugin-dev.tc191.spw.lyricsbridge-*` 再重启。

插件不申请任何 SPW 权限，曲目信息来自扩展点回调，封面和时长通过 `playerctl` 补；封面会先复制到 `~/.cache/spw-noctalia-lyrics/`（路径里不能带空格）。

### SPlayer Next

在 SPlayer Next 里打开「设置 → External API」（`externalApi.enabled = true`，默认端口 14558），hub 会轮询：

- `/api/now-playing`：曲目、位置、播放状态、`lyricAvailable`
- `/api/lyrics`：解析好的逐行 / 逐词歌词和翻译

不需要装任何 SPlayer Next 插件。SPlayer Next 没开时轮询失败会自动忽略。

## 接收端配置

### Noctalia lyrics 插件

歌词来源要切到 `external`，否则 Noctalia 自己也会联网抓歌词并覆盖推送：

```sh
noctalia msg config-set 'plugin_settings."h465855hgg/lyrics".lyrics_source' "'external'"
```

组件设置：

- `text_alignment` 用 `center` / `left`；`right` 时 cover 或 glyph 不会显示（组件自身的问题）
- 想在没有封面时显示音乐图标：`show_glyph = true`、`glyph = "music"`

### Kotonoha

`~/.config/kotonoha/config.json` 里把 `display_sources` 改成 `["adapter"]`（默认 `["mpris","cider","adapter"]`），否则 Kotonoha 自己的 MPRIS 流程会一直拿着显示所有权。改完重启 Kotonoha。

## 仲裁与转发

- 每个提供方超过 `LYRICS_HUB_STALE` 秒没更新就当离线，丢掉
- 优先选「正在播放」的提供方；多个都在播按 `LYRICS_HUB_PRIORITY` 顺序；都不播时取最近更新的那个
- 活跃提供方的曲目 / 歌词变了（或每隔 `LYRICS_HUB_FULL_REFRESH` 秒）→ 给两个显示端发全量；其余时间按 `LYRICS_HUB_CLOCK_INTERVAL` 发位置时钟
- **Noctalia**：逐词时间展开成逐字符 `chars`（文本对不齐就空数组，组件整行高亮）
- **Kotonoha**：逐词 `words` 要求拼起来等于整行文本；时钟每秒发一次（暂停也发），因为 Kotonoha 的 `MediaClock` 要 1.5 秒没前进且不是 `Playing` 才判暂停，暂停后最多会再走 1–1.5 秒才贴回

## 已知问题

- Noctalia 组件 `text_alignment = "right"` 时前缀（封面/图标）不渲染。
- Kotonoha 暂停后约 1–1.5 秒才停住（`STALL_GRACE`）。
- SPlayer Next 的 `externalApi.allowLan` 默认开着时会绑到 `0.0.0.0`，不放心的话在它设置里关掉 LAN 访问。
- hub 不持久化任何状态，重启后靠提供方下一次上报重建。

## 许可

MIT
