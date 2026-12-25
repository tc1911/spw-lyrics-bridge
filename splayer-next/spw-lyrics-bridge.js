/**
 * @name Salt Player 歌词桥
 * @id tc1911.spw-lyrics-bridge
 * @version 1.0.0
 * @description 从 Salt Player for Windows 的歌词桥插件读取当前曲目的歌词（LRC / 翻译 / YRC 逐字）作为 SPlayer Next 的歌词来源
 * @author tc1911
 * @homepage https://github.com/tc1911/spw-lyrics-bridge
 * @apiLevel 1
 * @grant network
 */
const BRIDGE_URL = "http://127.0.0.1:28746";
const SOURCE_KEY = "spw";

splayer.register({
  sources: {
    [SOURCE_KEY]: {
      name: "Salt Player",
      actions: ["musicSearch", "musicLyric"],
    },
  },
});

const normalize = (value) =>
  String(value ?? "")
    .toLowerCase()
    .replace(/[\s\u3000]+/g, " ")
    .trim();

const compact = (value) => normalize(value).replace(/ /g, "");

const matches = (track, keyword) => {
  const kw = normalize(keyword);
  const kwCompact = compact(keyword);
  if (!kw) return false;
  const title = normalize(track.title);
  const artist = normalize(track.artist);
  if (!title) return false;
  if (kw.includes(title) || title.includes(kw)) return true;
  if (artist && kw.includes(artist)) return true;
  const titleCompact = compact(track.title);
  if (titleCompact && (kwCompact.includes(titleCompact) || titleCompact.includes(kwCompact))) {
    return true;
  }
  return false;
};

splayer.on("musicSearch", async ({ keyword }) => {
  try {
    const response = await splayer.request(BRIDGE_URL + "/spw/current", {
      responseType: "json",
      timeout: 3000,
    });
    if (response.status !== 200 || !response.body || !response.body.track) {
      return { list: [] };
    }
    const track = response.body.track;
    if (!track.id || !matches(track, keyword)) {
      return { list: [] };
    }
    return {
      list: [
        {
          id: String(track.id),
          name: String(track.title || ""),
          singer: String(track.artist || ""),
          album: String(track.album || ""),
          durationMs: Number(track.durationMs) || 0,
        },
      ],
    };
  } catch (error) {
    splayer.log.warn("[spw] search failed: " + (error && error.message ? error.message : error));
    return { list: [] };
  }
});

splayer.on("musicLyric", async ({ musicInfo }) => {
  try {
    const id = musicInfo && musicInfo.id ? String(musicInfo.id) : "";
    const url = BRIDGE_URL + "/spw/lyrics" + (id ? "?id=" + encodeURIComponent(id) : "");
    const response = await splayer.request(url, {
      responseType: "json",
      timeout: 3000,
    });
    if (response.status !== 200 || !response.body || !response.body.lrc) {
      return { lyric: "" };
    }
    const data = response.body;
    return {
      lyric: String(data.lrc || ""),
      tlyric: String(data.tlyric || ""),
      rlyric: "",
      awlyric: String(data.awlyric || ""),
    };
  } catch (error) {
    splayer.log.warn("[spw] lyric failed: " + (error && error.message ? error.message : error));
    return { lyric: "" };
  }
});
