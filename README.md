# 华为音乐接口（Huawei Music API）

从 ZYMusic 中抽取的华为音乐接口 Kotlin 实现，单文件、无第三方网络库依赖，可直接放进 Android 或 Kotlin/JVM 项目使用。

接口文件：[`src/HuaweiMusic.kt`](src/HuaweiMusic.kt)

## 能做什么

- 搜索歌曲、专辑、歌手、歌单
- 歌单、专辑、歌手详情与歌曲列表
- 单曲详情
- 播放取链，自动按音质从高到低降档
- 歌词：普通 LRC 与华为逐字歌词（HMRC）
- 华为账号 OAuth 登录（PKCE），换取华为音乐会话
- 登录后读取我喜欢的音乐、收藏与自建歌单

## 依赖

- Kotlin 标准库
- `org.json`：Android 自带；纯 JVM 项目需自行引入 `org.json:json`
- JDK 8+（用到 `java.util.Base64`）；Android API 26+ 可直接用，低版本需把 `base64Url` 换成 `android.util.Base64`

所有接口都是同步阻塞调用，请在子线程或协程 IO 调度器中调用，不要在主线程直接调用。

## 快速开始

把 `src/HuaweiMusic.kt` 复制到你的项目，包名是 `huawei.music`，按需修改。

```kotlin
import huawei.music.HuaweiMusic

// 搜索歌曲
val tracks = HuaweiMusic.search("周杰伦")
tracks.forEach { println("${it.name} - ${it.artists} (${it.id})") }

// 取播放地址：传 Track.extraId，不要只传 id，extraId 里还带歌词地址
val first = tracks.first()
val (url, qualityLabel) = HuaweiMusic.playUrl(first.extraId)
if (url != null) {
    println("播放地址：$url，音质：$qualityLabel")
} else {
    println("取链失败：$qualityLabel")
}

// 歌词
val lines = HuaweiMusic.lyrics(first.extraId)
lines.forEach { println("[${it.timeMs}ms] ${it.text}") }
```

## 接口清单

基础域名：`https://api-drcn.music.dbankcloud.cn`

每个请求都带 `Authorization: Digest username=app-music-baseline, nonce=<随机>, created=<UTC 时间>`，登录后需要鉴权的请求再追加 `, token=<华为音乐会话 token>`。代码已封装，一般不用自己拼。

| 功能 | 方法 | 上游接口 | 说明 |
| --- | --- | --- | --- |
| 搜歌曲 | `search(keyword)` | POST `/music-search-service/v10/service/fuzzysearch`，`contentType=1` | 返回 `List<Track>`，默认 30 首 |
| 搜专辑 | `searchAlbums(keyword)` | 同上，`contentType=2` | 返回 `List<Album>` |
| 搜歌手 | `searchArtists(keyword)` | 同上，`contentType=3` | 返回 `List<Artist>` |
| 搜歌单 | `searchPlaylists(keyword)` | 同上，`contentType=4` | 返回 `List<Playlist>` |
| 首页分区 | `homeSections()` | 歌单搜索组合 | 热歌、流行、华语、经典四组歌单 |
| 歌单歌曲 | `playlistTracks(extraId)` | POST `/music-operation-service/v2/service/musiclist/detail/bymusiclistid`；自建歌单走 GET `/music-userbehavior-service/v1/service/playlist/detail/all` | 自动分页，每页 50，上限 5000 首 |
| 专辑歌曲 | `albumTracks(albumId)` | GET `/music-metacontent-service/v1/service/album/detail/byalbumcode` | 自动分页，上限 300 首 |
| 歌手歌曲 | `artistTracks(artistId)` | POST `/music-metacontent-service/v2/service/artist/detail/byartistcode` | 热门 50 首 |
| 单曲详情 | `songDetail(songId)` | 依次尝试 song/detail、content/detail，失败再搜索兜底 | 返回 `Track?` |
| 专辑信息 | `albumInfo(albumId)` | GET album/detail | 返回 `Album?` |
| 歌手信息 | `artistInfo(artistId)` | POST artist/detail | 返回 `Artist?` |
| 歌单信息 | `playlistInfo(playlistId)` | POST musiclist/detail | 返回 `Playlist?` |
| 我的歌单 | `userPlaylists()` | POST `/music-userbehavior-service/v3/service/favorite/simple/all` | 需登录；含我喜欢的音乐、收藏歌单、自建歌单 |
| 我喜欢的音乐 | `likedTracks()` | 同上（带缓存） | 需先登录 |
| 播放取链 | `playUrl(extraId)` | POST `/music-play-service/v3/service/file/bycontentcode` | 返回 `Pair<播放地址?, 音质名或错误信息>` |
| 歌词 | `lyrics(extraId)` | 歌曲自带的歌词地址 | 逐字歌词优先，失败回退 LRC |

## 数据结构

```kotlin
data class Track(
    val id: String,          // 华为 contentID
    val name: String,        // 歌名
    val artists: String,     // 歌手
    val album: String,       // 专辑
    val coverUrl: String,    // 封面
    val durationMs: Long,    // 时长，毫秒
    val extraId: String      // contentID|歌词地址|逐字歌词地址，取链和歌词都要传这个
)

data class Album(val id: String, val name: String, val artist: String, val coverUrl: String, val extraId: String)
data class Artist(val id: String, val name: String, val avatarUrl: String, val albumCount: Int, val musicCount: Int, val extraId: String)
data class Playlist(val id: String, val name: String, val coverUrl: String, val trackCount: Int, val playCount: Long, val extraId: String)
data class LyricLine(val timeMs: Long, val text: String, val syllables: List<LyricSyllable> = emptyList())
data class LyricSyllable(val text: String, val startMs: Long, val endMs: Long)
```

注意 `Playlist.extraId` 带前缀：`playlist:<id>` 是普通歌单，`owned:<id>` 是登录用户的自建歌单，`liked` 是我喜欢的音乐。`playlistTracks` 靠这个前缀分流，不要自己改。

## 取链与音质

`playUrl` 依次尝试四档，拿到完整地址就返回：

| qualityType | 音质 |
| --- | --- |
| `7` | 超清无损 FLAC |
| `3` | 无损 FLAC |
| `2` | HQ 320k |
| `1` | 标准 128k |

会员歌曲未登录或无会员时，上游可能返回试听片段。代码会识别试听区间并继续降档，全部是试听则返回失败和提示，不会把试听地址当完整歌曲交出去。

常见错误码：

- `142400`：会员歌曲，需登录有会员的华为账号
- `142411`：超清无损需超钻会员，自动降档
- `142409`：超清无损需超级音乐会员，自动降档
- `990006` / `100300` / `401` / `403`：会话失效，会触发 `onSessionInvalid` 回调

音频请在客户端直连播放，不要经自己的服务器代理转发。

## 登录流程（OAuth + PKCE）

登录走华为官方 OAuth 页面，用户在 WebView 里输入账号密码，本代码不接触密码。

```kotlin
// 1. 生成登录尝试，拿到授权页地址
val attempt = HuaweiMusic.createLoginAttempt()
// 在 WebView 打开 attempt.url

// 2. WebView 跳转到 hms://redirect_uri?... 时拦截
if (HuaweiMusic.isCallback(url)) {
    // 3. 换取华为音乐会话：返回 token to snsUserId
    val (token, snsUserId) = HuaweiMusic.completeLogin(url, attempt)
    HuaweiMusic.token = token
    HuaweiMusic.snsUserId = snsUserId
    HuaweiMusic.loginAtMs = System.currentTimeMillis()
    // 之后 userPlaylists()、likedTracks()、会员取链即可用
}
```

内部步骤：

1. 生成 PKCE `code_verifier` 与 `state`，拼授权地址 `https://oauth-login.platform.hicloud.com/oauth2/v3/authorize`，参数含 `client_id=101444301`、`redirect_uri=hms://redirect_uri`、`response_type=code`、`scope=openid`、`code_challenge_method=S256`。
2. 回调校验 `state`，取 `code`，POST `https://oauth-login.cloud.huawei.com/oauth2/v3/token` 换 `access_token`。
3. 用 `access_token` 调 `/music-odpapp-service/v5/service/userinfo/loginex`，换华为音乐自己的 `token` 与 `snsUserID`，后续请求带这个 token。

会话约 7 天过期，`HuaweiMusic.sessionExpired` 可判断，过期需重新登录。`clearSession()` 清除会话与喜欢缓存。把 token 持久化时请加密存储，不要明文写日志。

## 更多示例

```kotlin
// 搜歌单并打开
val playlists = HuaweiMusic.searchPlaylists("华语经典")
val songs = HuaweiMusic.playlistTracks(playlists.first().extraId)

// 专辑
val albums = HuaweiMusic.searchAlbums("叶惠美")
val albumSongs = HuaweiMusic.albumTracks(albums.first().extraId)

// 歌手
val artists = HuaweiMusic.searchArtists("周杰伦")
val artistSongs = HuaweiMusic.artistTracks(artists.first().extraId)

// 登录后我的歌单与喜欢
val mine = HuaweiMusic.userPlaylists()
val liked = HuaweiMusic.likedTracks()
```

## 注意事项与风险

- 这是非官方接口整理，来自 ZYMusic 的实际使用代码，华为随时可能改接口、加风控或封禁，接口可用性不保证。
- 登录用的 `client_id` 是华为官方客户端的标识，公开使用有被华为封禁的风险，封了登录就失效；介意请换成你自己在华为开发者联盟申请的 client_id，并同步改 `redirect_uri` 与回调处理。
- 未登录只能搜歌、看歌单专辑歌手，取链以免费歌曲和试听为主；完整播放会员歌曲需要用户自己登录有会员的华为账号。
- 不要把用户的 token、Cookie、账号信息上传到你的服务器或写进公开仓库。
- 请求频率请克制，批量抓取容易触发风控；搜索结果默认 30 条，歌单分页已内置上限。
- 音乐版权归权利方所有，本仓库只提供接口调用代码，请勿用于侵权分发。

## 来源

抽取自 ZYMusic 的华为音乐模块，抽取时去掉了对 ZYMusic 内部数据类的依赖，数据结构与歌词解析改为自带实现，接口地址、参数与降档逻辑保持原样。

## CPPlayer 插件（kmp-sdk-v1）

本仓库同时提供可直接导入 CPPlayer 的 JS 音源插件，按 CPPlayer-KMP 的 `kmp-sdk-v1` 契约编写：

```text
plugin/
├── manifest.json   插件清单：id=huawei-music，type=js，contract=kmp-sdk-v1
└── index.js        入口：globalThis.provider
dist/
└── huawei-music-0.1.0.zip   打好的安装包（manifest.json + index.js）
publish.json        发布到 CPPlayer-Plugins-KMP v2 目录的配置
```

插件能力：歌曲搜索/详情/取链、歌单搜索/详情/歌曲、我的歌单、专辑搜索/详情、歌手搜索/详情/歌曲、歌词。音质四档：标准 128k、HQ 320k、无损 FLAC、超清无损 FLAC，取链自动降档且只返回完整地址，不返回试听片段。

手动导入：把 `dist/huawei-music-0.1.0.zip` 导入 CPPlayer 即可。未登录可搜索与播放免费歌曲；会员歌曲与我的歌单需要在插件设置里填华为音乐会话 Token 与 snsUserID（登录换取方法见上文 OAuth 流程，Kotlin 版 `src/HuaweiMusic.kt` 有完整实现）。

自己重新打包：

```bash
cd plugin && zip -r ../dist/huawei-music-0.1.0.zip manifest.json index.js
```

有 CPPlayer-KMP 工作区时也可以用官方打包脚本校验：

```powershell
node provider-contract/pack.mjs <本仓库>/plugin -o dist/huawei-music-0.1.0.zip
node provider-sdk-kmp/js/dev.mjs <本仓库>/plugin --search 周杰伦 --limit 10
```

## PR 到 CPPlayer-Plugins-KMP v2

目标仓库：https://github.com/Aurora-Nasa-1/CPPlayer-Plugins-KMP ，v2 是主分支的 `v2/index.json` 目录，不要手改这个文件，它由发布脚本生成。

标准流程：

1. 先在本仓库发 Release，tag 用 `v0.1.0`，附件放 `dist/huawei-music-0.1.0.zip`。
2. Fork 并克隆 CPPlayer-Plugins-KMP 到本地，与本仓库同级目录（`publish.json` 里 `catalog` 指向 `../CPPlayer-Plugins-KMP`）。
3. 在 CPPlayer-KMP 工作区运行发布脚本，它会打包、更新 `v2/index.json` 与 v1 投影：

```powershell
pwsh -File scripts/publish-plugin.ps1 -Config <本仓库>/publish.json -Publish
```

4. 在 CPPlayer-Plugins-KMP 里校验目录：

```text
python scripts/validate_catalog.py --verify-packages
```

5. 向 CPPlayer-Plugins-KMP 提 PR，说明：新增华为音乐音源、插件 id `huawei-music`、版本 0.1.0、JS 运行时全平台通用、能力清单、Release 附件地址。等维护者合并后，CPPlayer 插件中心即可搜到。

注意：`publish.json` 的 `publisher` 与 `releaseRepo` 按发布者账号填写；换账号发布时同步修改。v1 目录只服务旧客户端，本插件只进 v2。
