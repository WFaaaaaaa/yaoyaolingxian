const BASE = "https://api-drcn.music.dbankcloud.cn";
const CLIENT_ID = "101444301";

function failure(category, message, options) {
    return Object.assign(Error(message), { category }, options || {});
}

function tokenOf(context) {
    const settings = context.settings || {};
    return String(settings.token || context.credential || "");
}

function authHeader(context, authenticated) {
    const created = new Date().toISOString().replace(/\.\d{3}Z$/, "Z");
    const nonce = Math.random().toString(16).slice(2) + Math.random().toString(16).slice(2);
    let value = "Digest username=app-music-baseline, nonce=" + nonce + ", created=" + created;
    const token = tokenOf(context);
    if (authenticated && token) value += ", token=" + token;
    return value;
}

async function request(context, path, body, authenticated) {
    const response = await context.http({
        url: path.startsWith("http") ? path : BASE + path,
        method: body == null ? "GET" : "POST",
        headers: [
            { name: "Authorization", value: authHeader(context, authenticated) },
            { name: "Content-Type", value: "application/json" }
        ],
        body: body == null ? undefined : context.utf8(JSON.stringify(body))
    });
    if (response.status < 200 || response.status >= 400) {
        throw failure("Network", "华为音乐接口 HTTP " + response.status);
    }
    const text = context.text(response.body);
    return text ? JSON.parse(text) : {};
}

function post(context, path, body, authenticated) {
    return request(context, path, body, authenticated);
}

function get(context, path, params, authenticated) {
    const query = Object.keys(params).map(k => encodeURIComponent(k) + "=" + encodeURIComponent(params[k])).join("&");
    return request(context, path + "?" + query, null, authenticated);
}

function ok(root) {
    return root && root.result && root.result.resultCode === "000000";
}

function exInfo(o) {
    const raw = o ? o.contentExInfo : null;
    if (!raw) return {};
    if (typeof raw === "object") return raw;
    try { return JSON.parse(raw); } catch (e) { return {}; }
}

function coverOf(o) {
    if (!o) return null;
    const pic = o.picture;
    const url = pic && typeof pic === "object"
        ? (pic.middleImgURL || pic.bigImgURL || pic.smallImgURL || "")
        : String(pic || "");
    return url ? url.replace("http://", "https://") : null;
}

function durationMs(o) {
    const ex = exInfo(o);
    const files = ex.completeFileInfos;
    if (files && typeof files === "object") {
        for (const key of Object.keys(files)) {
            const sec = Number(files[key] && files[key].duration);
            if (sec > 0) return Math.round(sec * 1000);
        }
    }
    const direct = Number(o.duration);
    if (direct > 0 && direct <= 100000) return Math.round(direct * 1000);
    return direct > 0 ? Math.round(direct) : 0;
}

function toTrack(o) {
    if (!o) return null;
    const id = String(o.contentID || o.contentCode || "");
    const name = String(o.contentName || o.songName || "");
    if (!id || !name) return null;
    const ex = exInfo(o);
    let lyricsObj = {};
    const lyricsRaw = ex.lyrics;
    if (lyricsRaw && typeof lyricsRaw === "object") lyricsObj = lyricsRaw;
    else if (typeof lyricsRaw === "string") { try { lyricsObj = JSON.parse(lyricsRaw); } catch (e) { lyricsObj = {}; } }
    const lrc = String(o.lyricAddress || ex.lyricAddres || lyricsObj.lineByLineLyric || "");
    const word = String(lyricsObj.wordByWordLyric || "");
    const artist = String(o.artistName || ex.artistNames || String(o.subTitle || "").split(" - ")[0] || "");
    return {
        id: [id, encodeURIComponent(lrc), encodeURIComponent(word)].join("|"),
        title: name,
        artists: artist ? [{ id: null, name: artist }] : [],
        durationMs: durationMs(o),
        album: String(o.albumName || ex.albumName || "") || null,
        albumId: String(o.albumID || o.albumCode || ex.albumID || "") || null,
        coverUrl: coverOf(o)
    };
}

function toTracks(arr) {
    return (Array.isArray(arr) ? arr : []).map(toTrack).filter(Boolean);
}

function toPlaylist(o, extra) {
    if (!o) return null;
    const id = String(o.contentID || o.playListID || "");
    const name = String(o.contentName || o.playListName || "");
    if (!id || !name) return null;
    return {
        id: extra + ":" + id,
        title: name,
        coverUrl: coverOf(o),
        trackCount: Number(o.totalCount) || null,
        creatorId: null,
        creatorName: null,
        description: null
    };
}

async function searchRaw(context, keyword, type, limit, offset) {
    return post(context, "/music-search-service/v10/service/fuzzysearch", {
        contentType: type,
        correct: "1",
        limit: String(limit || 30),
        queryWord: keyword,
        start: String(offset || 0)
    }, false);
}

function page(items, request) {
    return { items: items.slice(0, request.limit || 30), total: null, hasMore: items.length >= (request.limit || 30) };
}

async function playlistTracks(context, extraId, limit, offset) {
    const kind = extraId.includes(":") ? extraId.split(":")[0] : "playlist";
    const id = extraId.includes(":") ? extraId.slice(extraId.indexOf(":") + 1) : extraId;
    if (kind === "owned") {
        const root = await get(context, "/music-userbehavior-service/v1/service/playlist/detail/all", {
            playListID: id, start: String(offset || 0), limit: String(limit || 50)
        }, true);
        const arr = root.playListInfoEx && root.playListInfoEx.playListSongInfoList;
        return toTracks(arr);
    }
    const root = await post(context, "/music-operation-service/v2/service/musiclist/detail/bymusiclistid", {
        musicListID: id, copyrightSwitch: "1", start: offset || 0, limit: String(limit || 50)
    }, Boolean(tokenOf(context)));
    const arr = root.musicListInfoEx && root.musicListInfoEx.songSimpleInfos;
    return toTracks(arr);
}

async function albumTracks(context, albumId, limit, offset) {
    const root = await get(context, "/music-metacontent-service/v1/service/album/detail/byalbumcode", {
        albumCode: albumId, start: String(offset || 0), limit: String(limit || 50)
    }, false);
    const arr = root.albumInfoEx && root.albumInfoEx.songSimpleInfos;
    return toTracks(arr);
}

async function fetchText(context, url) {
    const response = await context.http({ url: url.replace("http://", "https://"), method: "GET", headers: [] });
    if (response.status < 200 || response.status >= 400) throw failure("Network", "歌词下载失败 HTTP " + response.status);
    return context.text(response.body);
}

const QUALITY_TIERS = [
    ["7", "hi-res"],
    ["3", "lossless"],
    ["2", "high"],
    ["1", "standard"]
];

globalThis.provider = {
    capabilities: [
        "tracks.search", "tracks.get", "tracks.resolve",
        "playlists.search", "playlists.get", "playlists.tracks", "playlists.user",
        "albums.search", "albums.get",
        "artists.search", "artists.get", "artists.tracks",
        "lyrics.get"
    ],

    async search(request, context) {
        const root = await searchRaw(context, request.keyword, "1", request.limit, request.offset);
        return page(toTracks(root.songSimpleInfos), request);
    },

    async get(request, context) {
        const contentId = String(request.id).split("|")[0];
        const attempts = [
            () => get(context, "/music-metacontent-service/v1/service/song/detail/bysongcode", { songCode: contentId }, false),
            () => post(context, "/music-metacontent-service/v2/service/song/detail/bysongcode", { songCode: contentId }, false),
            () => get(context, "/music-metacontent-service/v1/service/content/detail/bycontentcode", { contentCode: contentId, contentType: "1" }, false)
        ];
        for (const attempt of attempts) {
            try {
                const root = await attempt();
                const found = findTrack(root, 0);
                if (found) return found;
            } catch (e) { }
        }
        const root = await searchRaw(context, contentId, "1", 30, 0);
        const hit = toTracks(root.songSimpleInfos).find(t => t.id.split("|")[0] === contentId);
        if (!hit) throw failure("NotFound", "华为音乐未找到该歌曲");
        return hit;
    },

    async resolve(request, context) {
        const contentId = String(request.id).split("|")[0];
        if (!contentId) throw failure("NotFound", "华为歌曲 ID 无效");
        const wanted = String(request.quality || "standard");
        const startIndex = Math.max(0, QUALITY_TIERS.findIndex(t => t[1] === wanted));
        let lastError = "华为音乐取链失败";
        for (const [quality, label] of QUALITY_TIERS.slice(startIndex < 0 ? 0 : startIndex)) {
            const root = await post(context, "/music-play-service/v3/service/file/bycontentcode", {
                contentCode: contentId, contentType: "1", qualityType: quality
            }, Boolean(tokenOf(context)));
            const url = String(root.fileURL || "");
            if (ok(root) && url) {
                const audition = Number(root.auditionTime) || 0;
                const begin = Number(root.auditionBegin);
                const end = Number(root.auditionEnd);
                const fragment = end > begin && begin >= 0 && end - begin >= 1 && end - begin <= 90000;
                if (fragment || (audition >= 1 && audition <= 90000)) {
                    lastError = "华为音乐会员歌曲，登录有会员的华为账号后可完整播放";
                    continue;
                }
                const actual = QUALITY_TIERS.find(t => t[0] === String(root.playQuality || quality));
                return {
                    url: url.replace("http://", "https://"),
                    actualQuality: actual ? actual[1] : label,
                    headers: [],
                    format: label === "lossless" || label === "hi-res" ? "FLAC" : null
                };
            }
            const code = root.result && root.result.resultCode;
            if (code === "142400") lastError = "华为音乐会员歌曲，登录有会员的华为账号后可播放";
            else if (code === "142411") lastError = "华为音乐超清无损需超钻会员，已自动降档";
            else if (code === "142409") lastError = "华为音乐超清无损需超级音乐会员，已自动降档";
            else if (root.result && root.result.resultMessage) lastError = String(root.result.resultMessage);
        }
        throw failure("Authentication", lastError, { reason: "auth.entitlement_required", userMessage: lastError });
    },

    async searchPlaylists(request, context) {
        const root = await searchRaw(context, request.keyword, "4", request.limit, request.offset);
        return page((root.musicListSimpleInfos || []).map(o => toPlaylist(o, "playlist")).filter(Boolean), request);
    },

    async getPlaylist(request, context) {
        const id = String(request.id).includes(":") ? String(request.id).slice(String(request.id).indexOf(":") + 1) : String(request.id);
        const root = await post(context, "/music-operation-service/v2/service/musiclist/detail/bymusiclistid", {
            musicListID: id, copyrightSwitch: "1", start: 0, limit: "1"
        }, Boolean(tokenOf(context)));
        const ex = root.musicListInfoEx || {};
        const info = ex.musicListSimpleInfo || ex.musicListInfo || ex;
        const playlist = toPlaylist(Object.assign({ contentID: id }, info), "playlist");
        if (!playlist) throw failure("NotFound", "华为音乐未找到该歌单");
        return playlist;
    },

    async getPlaylistTracks(request, context) {
        const items = await playlistTracks(context, String(request.id), request.limit, request.offset);
        return page(items, request);
    },

    async getUserPlaylists(request, context) {
        const snsUserId = String((context.settings || {}).snsUserId || request.id || "");
        if (!tokenOf(context) || !snsUserId) {
            throw failure("Authentication", "请先在插件设置填写华为音乐 Token 与 snsUserID", { reason: "auth.login_required" });
        }
        const root = await post(context, "/music-userbehavior-service/v3/service/favorite/simple/all", {
            targetSnsUserID: snsUserId,
            start: request.offset || 0,
            limit: request.limit || 50,
            contentTypes: ["1", "4", "5", "7"]
        }, true);
        if (!ok(root)) throw failure("Authentication", "华为音乐登录已失效，请重新登录", { reason: "auth.session_expired" });
        const out = [];
        const liked = [];
        for (const item of root.favoriteInfos || []) {
            const info = item.contentSimpleInfo || item.simpleInfo || item.contentInfo || item;
            const type = String(info.contentType || item.contentType || "");
            if (type === "1") { const t = toTrack(info); if (t) liked.push(t); }
            else if (type === "4" || type === "7") { const p = toPlaylist(info, "playlist"); if (p) out.push(p); }
            else if (type === "5") { const p = toPlaylist(info, "owned"); if (p) out.push(p); }
        }
        if (liked.length && !(request.offset > 0)) {
            out.unshift({ id: "liked", title: "我喜欢的音乐", coverUrl: liked[0].coverUrl, trackCount: liked.length, creatorId: null, creatorName: null, description: null });
        }
        return page(out, request);
    },

    async searchAlbums(request, context) {
        const root = await searchRaw(context, request.keyword, "2", request.limit, request.offset);
        const items = (root.albumSimpleInfos || []).map(o => {
            const id = String(o.contentID || "");
            if (!id) return null;
            const artist = String(o.artistName || o.subTitle || "");
            return {
                id: id,
                title: String(o.contentName || ""),
                artists: artist ? [{ id: null, name: artist }] : [],
                coverUrl: coverOf(o),
                trackCount: null,
                releasedAtEpochMs: null,
                company: null,
                description: null
            };
        }).filter(Boolean);
        return page(items, request);
    },

    async getAlbum(request, context) {
        const albumId = String(request.id);
        const root = await get(context, "/music-metacontent-service/v1/service/album/detail/byalbumcode", {
            albumCode: albumId, start: "0", limit: "50"
        }, false);
        const ex = root.albumInfoEx || {};
        const info = ex.albumSimpleInfo || ex.albumInfo || ex;
        const name = String(info.contentName || info.albumName || info.name || "");
        if (!name) throw failure("NotFound", "华为音乐未找到该专辑");
        const artist = String(info.artistName || info.subTitle || "");
        return {
            album: {
                id: albumId,
                title: name,
                artists: artist ? [{ id: null, name: artist }] : [],
                coverUrl: coverOf(info) || coverOf(ex),
                trackCount: null,
                releasedAtEpochMs: null,
                company: null,
                description: null
            },
            tracks: toTracks(ex.songSimpleInfos)
        };
    },

    async searchArtists(request, context) {
        const root = await searchRaw(context, request.keyword, "3", request.limit, request.offset);
        const items = (root.artistSimpleInfos || []).map(o => {
            const id = String(o.contentID || "");
            if (!id) return null;
            return {
                id: id,
                name: String(o.contentName || ""),
                avatarUrl: coverOf(o),
                description: null,
                aliases: [],
                albumCount: Number(o.onlineAlbumNum) || null,
                trackCount: Number(o.onlineCount) || null
            };
        }).filter(Boolean);
        return page(items, request);
    },

    async getArtist(request, context) {
        const artistId = String(request.id);
        const root = await post(context, "/music-metacontent-service/v2/service/artist/detail/byartistcode", {
            artistCode: artistId, songNum: 1, albumNum: 1
        }, false);
        const ex = root.artistInfoEx || {};
        const info = ex.artistSimpleInfo || ex.artistInfo || ex;
        const name = String(info.contentName || info.artistName || info.name || "");
        if (!name) throw failure("NotFound", "华为音乐未找到该歌手");
        return {
            id: artistId,
            name: name,
            avatarUrl: coverOf(info) || coverOf(ex),
            description: null,
            aliases: [],
            albumCount: Number(info.onlineAlbumNum) || null,
            trackCount: Number(info.onlineCount) || null
        };
    },

    async getArtistTracks(request, context) {
        const root = await post(context, "/music-metacontent-service/v2/service/artist/detail/byartistcode", {
            artistCode: String(request.id), songNum: 50, albumNum: 20
        }, false);
        const arr = root.artistInfoEx && root.artistInfoEx.songSimpleInfos;
        const items = toTracks(arr).slice(request.offset || 0, (request.offset || 0) + (request.limit || 30));
        return { items: items, total: null, hasMore: false };
    },

    async getLyrics(request, context) {
        const parts = String(request.id).split("|");
        const wordUrl = parts[2] ? decodeURIComponent(parts[2]) : "";
        const lrcUrl = parts[1] ? decodeURIComponent(parts[1]) : "";
        if (wordUrl) {
            try {
                const text = await fetchText(context, wordUrl);
                if (text.trim()) return { id: String(request.id), lrc: hmrcToLrc(text), ttml: null, yrc: null, translation: null, romanization: null };
            } catch (e) { }
        }
        if (!lrcUrl) throw failure("NotFound", "华为音乐无歌词");
        const text = await fetchText(context, lrcUrl);
        if (!text.trim()) throw failure("NotFound", "华为音乐无歌词");
        return { id: String(request.id), lrc: text, ttml: null, yrc: null, translation: null, romanization: null };
    }
};

function findTrack(node, depth) {
    if (!node || depth > 6) return null;
    if (Array.isArray(node)) {
        for (const item of node) {
            const found = findTrack(item, depth + 1);
            if (found) return found;
        }
        return null;
    }
    if (typeof node === "object") {
        const track = toTrack(node);
        if (track) return track;
        for (const key of Object.keys(node)) {
            const found = findTrack(node[key], depth + 1);
            if (found) return found;
        }
    }
    return null;
}

function hmrcToLrc(text) {
    const lines = [];
    for (const raw of text.split(/\r?\n/)) {
        const match = raw.trim().match(/^\[(\d+),(\d+)\](.*)$/);
        if (!match) continue;
        const startMs = Number(match[1]);
        const body = match[3].replace(/<\d+,\d+>/g, "").trim();
        if (!body) continue;
        const min = Math.floor(startMs / 60000);
        const sec = Math.floor((startMs % 60000) / 1000);
        const cs = Math.floor((startMs % 1000) / 10);
        lines.push("[" + String(min).padStart(2, "0") + ":" + String(sec).padStart(2, "0") + "." + String(cs).padStart(2, "0") + "]" + body);
    }
    return lines.join("\n");
}
