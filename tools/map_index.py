"""Regenerates app/src/main/assets/maps.tsv, the list of Mapsforge maps the app can search.

Crawls the directory listings of download.mapsforge.org/maps/v5/ and writes one
`path<TAB>approximate bytes` line per .map file.

    python3 tools/map_index.py app/src/main/assets/maps.tsv
"""
import re
import sys
import urllib.request
from concurrent.futures import ThreadPoolExecutor

BASE = "https://download.mapsforge.org/maps/v5/"


def listing(path):
    req = urllib.request.Request(BASE + path, headers={"User-Agent": "mitwit-map-index"})
    html = urllib.request.urlopen(req, timeout=60).read().decode()
    out = []
    for line in html.splitlines():
        m = re.search(r'<a href="([^"?/][^"]*)">', line)
        if not m:
            continue
        sizes = re.findall(r'<td align="right">\s*([^<]*?)\s*</td>', line)
        out.append((m.group(1), sizes[-1] if sizes else "-"))
    return out


def size_bytes(s):
    mult = {"K": 1e3, "M": 1e6, "G": 1e9}
    return int(float(s[:-1]) * mult[s[-1]]) if s[-1] in mult else int(s)


def crawl(path):
    maps = []
    for href, size in listing(path):
        if href.endswith("/"):
            maps += crawl(path + href)
        elif href.endswith(".map"):
            maps.append((path + href, size_bytes(size)))
    return maps


def main():
    top = [h for h, _ in listing("") if h.endswith("/")]
    with ThreadPoolExecutor(8) as pool:
        maps = sorted(m for found in pool.map(crawl, top) for m in found)
    with open(sys.argv[1], "w") as f:
        for path, size in maps:
            f.write(f"{path}\t{size}\n")
    print(len(maps), "maps")


main()
