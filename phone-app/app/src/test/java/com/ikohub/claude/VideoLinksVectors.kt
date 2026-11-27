package com.ikohub.claude

/*
 * The shared VideoLinks vectors, embedded verbatim from slice H's generator output
 * (claude-box-media scratch/H/videolinks-vectors.json; iOS VideoLinksTests passes the same file).
 * Shape: {vectors: [{url, site, id, seconds}], labels: [{seconds, label}], pills: [{text, seconds, pill}]}.
 * Regenerate by re-embedding the JSON; do not hand-edit rows.
 */
internal const val VIDEO_LINKS_VECTORS_JSON = """
{
 "source": "slice H (claude-box-media), contract §4 + manager rules 1-7; generator scratch/H/gen-vectors.py",
 "notes": "site = VideoSite display name (YouTube/Vimeo/Twitch/TikTok/Video) or null when the URL is not a video. pills: link text + the URL's seconds -> pill text; a link text equal to the URL also gives '▶ <label>'.",
 "vectors": [
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://youtube.com/watch?v=dQw4w9WgXcQ&t=754",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 754
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=754s",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 754
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=12m34s",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 754
  },
  {
   "url": "https://www.youtube.com/watch?t=12m34s&v=dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 754
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=1h2m3s",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 3723
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=1H2M3S",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 3723
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=12m",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 720
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=1h",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 3600
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=754.9",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 754
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=754.5",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 754
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=0",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 0
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&start=754",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 754
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&start=90",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 90
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ#t=754s",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 754
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ#t=12m34s",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 754
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ#t=754",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 754
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=abc",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=soon",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=s",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=12:34",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=-5",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=99999999999",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://youtu.be/dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://youtu.be/dQw4w9WgXcQ?t=42",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 42
  },
  {
   "url": "http://youtu.be/dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtu.be/dQw4w9WgXcQ?t=42",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 42
  },
  {
   "url": "https://youtube.com/shorts/dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/shorts/dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/live/dQw4w9WgXcQ?t=90",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 90
  },
  {
   "url": "https://www.youtube.com/live/dQw4w9WgXcQ?t=10",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 10
  },
  {
   "url": "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://m.youtube.com/watch?v=dQw4w9WgXcQ&t=5",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 5
  },
  {
   "url": "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://WWW.YouTube.com./watch?v=dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "http://WWW.YouTube.com/watch?v=dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com./watch?v=dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=abc&start=10",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 10
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&start=10&t=20",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 20
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&start=10#t=30",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 10
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=abc&start=xyz#t=30s",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 30
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=abc#t=1m",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 60
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=360000",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 360000
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=100h",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 360000
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=360001",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=100h1s",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=9999999",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=360001&start=5",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": 5
  },
  {
   "url": "https://user@www.youtube.com/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://user:pass@youtu.be/dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://www.youtube.com:8443/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://youtu.be:444/dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "http://www.youtube.com:443/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://vimeo.com:8080/76979871",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://cdn.example.com:8443/clip.mp4",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://www.youtube.com:443/watch?v=dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "http://youtu.be:80/dQw4w9WgXcQ",
   "site": "YouTube",
   "id": "dQw4w9WgXcQ",
   "seconds": null
  },
  {
   "url": "https://vimeo.com/76979871",
   "site": "Vimeo",
   "id": "76979871",
   "seconds": null
  },
  {
   "url": "https://vimeo.com/76979871#t=1m2s",
   "site": "Vimeo",
   "id": "76979871",
   "seconds": 62
  },
  {
   "url": "https://vimeo.com/76979871#t=30s",
   "site": "Vimeo",
   "id": "76979871",
   "seconds": 30
  },
  {
   "url": "https://www.vimeo.com/76979871",
   "site": "Vimeo",
   "id": "76979871",
   "seconds": null
  },
  {
   "url": "https://vimeo.com/76979871/8272103f6e",
   "site": "Vimeo",
   "id": "76979871",
   "seconds": null
  },
  {
   "url": "https://vimeo.com/76979871/8272103f6e#t=45",
   "site": "Vimeo",
   "id": "76979871",
   "seconds": 45
  },
  {
   "url": "https://vimeo.com/76979871/8272103f6e/extra",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://vimeo.com/76979871/not-a-hash",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://vimeo.com/channels/staffpicks",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://vimeo.com.evil.com/76979871",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://www.twitch.tv/videos/123456789?t=1h2m3s",
   "site": "Twitch",
   "id": "123456789",
   "seconds": 3723
  },
  {
   "url": "https://www.twitch.tv/videos/1234567890?t=1h2m3s",
   "site": "Twitch",
   "id": "1234567890",
   "seconds": 3723
  },
  {
   "url": "https://twitch.tv/videos/1",
   "site": "Twitch",
   "id": "1",
   "seconds": null
  },
  {
   "url": "https://twitch.tv/somestreamer",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://www.twitch.tv/somestreamer",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://www.tiktok.com/@some.user/video/7234567890123456789",
   "site": "TikTok",
   "id": "7234567890123456789",
   "seconds": null
  },
  {
   "url": "https://www.tiktok.com/@some.user",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://www.tiktok.com/@u/photo/7234567890123456789",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://example.com/media/clip.MP4",
   "site": "Video",
   "id": "clip.MP4",
   "seconds": null
  },
  {
   "url": "https://cdn.example.com/media/clip.mp4",
   "site": "Video",
   "id": "clip.mp4",
   "seconds": null
  },
  {
   "url": "https://cdn.example.com/a/b/talk.webm#t=30",
   "site": "Video",
   "id": "talk.webm",
   "seconds": 30
  },
  {
   "url": "https://cdn.example.com/a/b/Talk.WEBM#t=75",
   "site": "Video",
   "id": "Talk.WEBM",
   "seconds": 75
  },
  {
   "url": "https://example.com/x/movie.mov",
   "site": "Video",
   "id": "movie.mov",
   "seconds": null
  },
  {
   "url": "https://example.com/x/movie.m4v",
   "site": "Video",
   "id": "movie.m4v",
   "seconds": null
  },
  {
   "url": "https://x.y/v.mov?t=3",
   "site": "Video",
   "id": "v.mov",
   "seconds": 3
  },
  {
   "url": "https://x.y/v.m4v",
   "site": "Video",
   "id": "v.m4v",
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/watch?v=short",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://youtu.be/",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://www.youtube.com/channel/UC123",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://youtube.com.evil.com/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://youtube.com.evil.example/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://evilyoutube.com/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://wwwyoutube.com/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://youtube.co/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://youtu.be.evil.com/dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://youtube.com@evil.com/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://youtube.com@evil.example/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://www.youtube.com@evil.com/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "javascript:alert(1)",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "javascript://www.youtube.com/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "file:///home/x/clip.mp4",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "file://www.youtube.com/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "ftp://youtube.com/watch?v=dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "ftp://youtu.be/dQw4w9WgXcQ",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "http://example.com/clip.mp4",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "http://cdn.example.com/clip.mp4",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://example.com/clip.mp4.html",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://cdn.example.com/clip.mp4.html",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "https://cdn.example.com/clip.mkv",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "not a url",
   "site": null,
   "id": null,
   "seconds": null
  },
  {
   "url": "",
   "site": null,
   "id": null,
   "seconds": null
  }
 ],
 "labels": [
  {
   "seconds": 0,
   "label": "0:00"
  },
  {
   "seconds": 5,
   "label": "0:05"
  },
  {
   "seconds": 7,
   "label": "0:07"
  },
  {
   "seconds": 59,
   "label": "0:59"
  },
  {
   "seconds": 754,
   "label": "12:34"
  },
  {
   "seconds": 3599,
   "label": "59:59"
  },
  {
   "seconds": 3600,
   "label": "1:00:00"
  },
  {
   "seconds": 3723,
   "label": "1:02:03"
  },
  {
   "seconds": 36000,
   "label": "10:00:00"
  },
  {
   "seconds": 360000,
   "label": "100:00:00"
  },
  {
   "seconds": -3,
   "label": "0:00"
  },
  {
   "seconds": -5,
   "label": "0:00"
  }
 ],
 "pills": [
  {
   "text": "12:34",
   "seconds": 754,
   "pill": "▶ 12:34"
  },
  {
   "text": "▶ 12:34",
   "seconds": 754,
   "pill": "▶ 12:34"
  },
  {
   "text": "1:02:03",
   "seconds": 754,
   "pill": "▶ 1:02:03"
  },
  {
   "text": "2:05",
   "seconds": 754,
   "pill": "▶ 2:05"
  },
  {
   "text": "123:45",
   "seconds": 754,
   "pill": "▶ 123:45"
  },
  {
   "text": "100:00:00",
   "seconds": 360000,
   "pill": "▶ 100:00:00"
  },
  {
   "text": "the chorus",
   "seconds": 754,
   "pill": "▶ 12:34 · the chorus"
  },
  {
   "text": "1234:56",
   "seconds": 754,
   "pill": "▶ 12:34 · 1234:56"
  },
  {
   "text": "12:3",
   "seconds": 754,
   "pill": "▶ 12:34 · 12:3"
  },
  {
   "text": "at 12:34",
   "seconds": 754,
   "pill": "▶ 12:34 · at 12:34"
  },
  {
   "text": "",
   "seconds": 754,
   "pill": "▶ 12:34"
  },
  {
   "text": "bridge",
   "seconds": 3723,
   "pill": "▶ 1:02:03 · bridge"
  }
 ]
}
"""
