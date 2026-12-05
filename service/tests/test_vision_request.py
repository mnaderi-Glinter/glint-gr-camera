"""Checks the request we send Claude and how we parse the reply, without network or API key."""

import json

import httpx2
import numpy as np
from PIL import Image

import anthropic
from grosscam.config import Settings
from grosscam.vision import analyze_scene, resized_size

SENT = {}


def handler(request: httpx2.Request) -> httpx2.Response:
    SENT["body"] = json.loads(request.content)
    SENT["headers"] = dict(request.headers)
    scene = {
        "objects": [
            {"type": "cassette", "box": [100, 50, 300, 150], "text": "26-436 TYR | G1-58_L",
             "text_legibility": "clear", "note": ""},
            {"type": "tissue", "box": [400, 400, 600, 500], "text": "", "text_legibility": "none", "note": ""},
        ],
        "tissue_pieces": 1, "tissue_obstructed": False, "image_issues": [], "tissue_description": "",
    }
    return httpx2.Response(200, json={
        "id": "msg_x", "type": "message", "role": "assistant", "model": "claude-opus-5-5",
        "content": [{"type": "text", "text": json.dumps(scene)}],
        "stop_reason": "end_turn", "stop_sequence": None,
        "usage": {"input_tokens": 10, "output_tokens": 10},
    })


def test_request_shape_and_box_rescaling():
    client = anthropic.Anthropic(api_key="test", http_client=httpx2.Client(transport=httpx2.MockTransport(handler)))
    img = Image.fromarray(np.zeros((3000, 4000, 3), np.uint8))  # 12 MP phone photo
    scene = analyze_scene(img, Settings(), client=client)

    body = SENT["body"]
    assert body["model"] == "claude-opus-5-5"
    assert body["fallbacks"] == "default"
    assert "server-side-fallback-2026-07-01" in SENT["headers"]["anthropic-beta"]
    assert body["output_config"]["effort"] == "low"
    assert body["messages"][0]["content"][0]["type"] == "image"

    rw, rh = resized_size(4000, 3000)
    cas = scene.objects[0]
    assert cas.box[0] == round(100 * 4000 / rw) and cas.box[3] == round(150 * 3000 / rh)
