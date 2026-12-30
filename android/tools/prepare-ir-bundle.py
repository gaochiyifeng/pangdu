"""Build the licensed offline SmartIR subset from a pinned upstream commit."""
import concurrent.futures
import base64
import hashlib
import json
import pathlib
import re
import urllib.request

COMMIT = "3dca407e3c475b57c02c08b97ae521a4ef0bbf43"
BASE = f"https://raw.githubusercontent.com/smartHomeHub/SmartIR/{COMMIT}/"
ROOT = pathlib.Path(__file__).resolve().parents[1] / "app/src/main/assets/ir-catalog"
BRANDS = {"midea", "gree", "haier", "hisense", "aux", "tcl", "panasonic", "daikin",
          "mitsubishi", "mitsubishi electric", "mitsubishi heavy industries", "xiaomi",
          "sony", "samsung", "philips", "lg", "toshiba", "hitachi", "sharp", "changhong", "konka"}


def fetch(path):
    request = urllib.request.Request(BASE + path, headers={"User-Agent": "Pangdu-offline-catalog"})
    with urllib.request.urlopen(request, timeout=30) as response:
        return response.read(2 * 1024 * 1024 + 1)


def entries(kind, doc):
    brand = ""
    found = []
    for line in doc.splitlines():
        if line.startswith("#### "):
            brand = re.sub("<[^>]*>", "", line[5:]).strip()
        match = re.search(r"\[(\d{1,6})\]\(\.\./codes/(climate|media_player)/(\d{1,6})\.json\)", line)
        if not match or match[1] != match[3] or match[2] != kind:
            continue
        columns = line[match.end():].strip().lstrip("|").split("|")
        if len(columns) >= 2 and columns[1].strip().lower() == "broadlink" and brand.lower() in BRANDS:
            found.append(dict(kind=kind, code=int(match[1]), manufacturer=brand, models=columns[0].strip()))
    selected = []
    for brand in dict.fromkeys(item["manufacturer"] for item in found):
        selected.extend([item for item in found if item["manufacturer"] == brand][:2])
    return selected


def preset(item):
    path = f"codes/{item['kind']}/{item['code']}.json"
    data = fetch(path)
    if len(data) > 2 * 1024 * 1024:
        raise ValueError(f"Oversize {path}")
    content = json.loads(data)
    if content.get("supportedController", "").lower() != "broadlink" or content.get("commandsEncoding", "").lower() != "base64":
        raise ValueError(f"Unsupported {path}")
    direct = {"off", "on", "power_off", "power_on", "power", "power_toggle", "volumeup", "volumedown", "volume_up", "volume_down"}
    if not any(key.lower() in direct and supported_packet(value) for key, value in content["commands"].items()):
        return None
    target = ROOT / path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(data)
    return item, dict(path=path, sha256=hashlib.sha256(data).hexdigest(), sizeBytes=len(data))


def supported_packet(value):
    """Only bundle packets within the existing Android decoder's documented limits."""
    try:
        if not isinstance(value, str) or not 8 <= len(value) <= 24000:
            return False
        data = base64.b64decode(value, validate=True)
        end = 4 + data[2] + 256 * data[3]
        if not (6 <= len(data) <= 16384 and data[0] == 0x26 and data[1] == 0 and 6 <= end <= len(data)):
            return False
        if len(data) - end > 16 or any(data[end:]):
            return False
        index, duration, count = 4, 0, 0
        while index < end:
            ticks = data[index]
            index += 1
            if ticks == 0:
                if index + 1 >= end:
                    return False
                ticks = 256 * data[index] + data[index + 1]
                index += 2
            micros = int(ticks * 32.84)
            duration += micros
            count += 1
            if not (1 <= micros <= 1000000 and duration < 2000000 and count <= 4096):
                return False
        return count >= 2
    except (ValueError, TypeError, IndexError):
        return False


if __name__ == "__main__":
    ROOT.mkdir(parents=True, exist_ok=True)
    chosen = []
    for kind, document in (("climate", "CLIMATE.md"), ("media_player", "MEDIA_PLAYER.md")):
        chosen.extend(entries(kind, fetch("docs/" + document).decode("utf-8")))
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        results = [result for result in pool.map(preset, chosen) if result is not None]
    for kind in ("climate", "media_player"):
        subset = [item for item, _ in results if item["kind"] == kind]
        if not subset:
            raise ValueError(f"No offline entries for {kind}")
        (ROOT / f"{kind}.json").write_text(json.dumps(subset, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (ROOT / "LICENSE.txt").write_bytes(fetch("LICENSE"))
    (ROOT / "SOURCE.json").write_text(json.dumps(dict(
        repository="https://github.com/smartHomeHub/SmartIR", commit=COMMIT, license="MIT",
        description="Unmodified Broadlink preset files; generated subset index. No waveform generation or hardware verification.",
        files=[record for _, record in results]), ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(dict(presets=len(results), bytes=sum(record["sizeBytes"] for _, record in results),
                         brands=sorted({item["manufacturer"] for item, _ in results})), ensure_ascii=False))
