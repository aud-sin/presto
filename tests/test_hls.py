import base64
import json
import random

import pytest

from presto.hls import master, media, previews, sample, select_variant
from presto.model import ByteRange, PrestoError

BASE = "https://media.example/master.m3u8?private=signature"


def test_selects_ap_full_width_hevc_dolby_vision_and_retains_steering():
    steering = base64.b64encode(json.dumps({"VERSION": 1, "TTL": 300, "PATHWAY-PRIORITY": ["ap", "fa"],
                                          "RELOAD-URI": "https://steer.example/?token=hidden"}).encode()).decode()
    text = f'''#EXTM3U
#EXT-X-CONTENT-STEERING:SERVER-URI="data:application/vnd.apple.steering-list;base64,{steering}",PATHWAY-ID="ap"
#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=80000000,URI="iframe.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=50000000,RESOLUTION=3840x1600,CODECS="hvc1.2",PATHWAY-ID="ap"
hdr.m3u8
#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=20000000,BANDWIDTH=28000000,RESOLUTION=3840x1600,CODECS="hvc1.2,ec-3",SUPPLEMENTAL-CODECS="dvh1.08.06/db1p",PATHWAY-ID="ap",STABLE-VARIANT-ID="best"
video.m3u8?child=signature
#EXT-X-STREAM-INF:BANDWIDTH=90000000,RESOLUTION=3840x1600,CODECS="dvh1.05.06",PATHWAY-ID="fa"
https://fa.example/video.m3u8
'''
    variants, observed = master(text, BASE)
    selected = select_variant(variants)
    assert selected.quality == "4K HEVC Dolby Vision"
    assert selected.stable_id == "best"
    assert selected.url == "https://media.example/video.m3u8?child=signature"
    assert observed == {"initial_pathway_id": "ap", "embedded": True, "server_hostname": None,
                        "version": 1, "ttl": 300, "pathway_priority": ["ap", "fa"],
                        "reload_hostname": "steer.example"}
    assert "signature" not in json.dumps(selected.public_record())


def test_unlabelled_variant_and_https_redirect_base():
    variants, _ = master('''#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,CODECS="avc1.1"
child/index.m3u8
''', BASE)
    assert select_variant(variants).url == "https://media.example/child/index.m3u8"


def test_byte_ranges_and_consecutive_sample():
    playlist = media('''#EXTM3U
#EXT-X-MEDIA-SEQUENCE:91
#EXTINF:3.0,
#EXT-X-BYTERANGE:40@100
segment.mp4
#EXTINF:4.5,
#EXT-X-BYTERANGE:25
segment.mp4
#EXTINF:7.0,
#EXT-X-GAP
missing.mp4
#EXT-X-ENDLIST
''', BASE)
    first, second = sample(playlist, 2, random.Random(42))
    assert (first.sequence, second.sequence) == (91, 92)
    assert second.span == ByteRange(140, 25)
    assert second.request_range(10) == ByteRange(140, 10)
    assert second.url == "https://media.example/segment.mp4"


@pytest.mark.parametrize("tag,uri,error", [
    ('#EXT-X-KEY:METHOD=AES-128,URI="key"', "seg", "encrypted"),
    ("#EXT-X-BYTERANGE:20", "seg", "byte range"),
    ("", "http://media.example/insecure", "HTTPS"),
])
def test_rejects_unsafe_or_unusable_media(tag, uri, error):
    with pytest.raises(PrestoError, match=error):
        media(f"#EXTM3U\n{tag}\n#EXTINF:4,\n{uri}\n#EXT-X-ENDLIST\n", BASE)


def test_catalogue_uses_preview_type_and_shelf_identifier():
    def item(kind):
        return {"type": kind, "targetType": "Show", "title": "Clip", "id": "preview",
                "playables": [{"assets": {"hlsUrl": "https://play-edge.itunes.apple.com/a.m3u8"}}]}

    reply = {"data": {"canvas": {"shelves": [{"id": "uts.col.Trailers.show", "title": "",
                                              "items": [item("Preview"), item("Episode")]}]}}}
    assert previews(reply, "show") == [("Clip", "preview", "https://play-edge.itunes.apple.com/a.m3u8")]
