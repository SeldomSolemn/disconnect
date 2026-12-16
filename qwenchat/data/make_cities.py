#!/usr/bin/env python3
"""Builds cities.tsv, the list of places used to name where a position is (geo.py), from GeoNames.

    python3 make_cities.py DIR > cities.tsv

DIR holds three files from https://download.geonames.org/export/dump/ : cities15000.zip (places with
more than 15,000 people), admin1CodesASCII.txt (names of states and provinces) and countryInfo.txt.
GeoNames data is licensed CC BY 4.0 (https://www.geonames.org/).

One line per place: latitude, longitude, name, state or province, country, time zone.
"""

import io
import sys
import zipfile
from pathlib import Path


def main():
    folder = Path(sys.argv[1])
    regions, countries = {}, {}
    for line in (folder / "admin1CodesASCII.txt").read_text(encoding="utf-8").splitlines():
        code, name = line.split("\t")[:2]
        regions[code] = name
    for line in (folder / "countryInfo.txt").read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            cells = line.split("\t")
            countries[cells[0]] = cells[4]
    rows = []
    with zipfile.ZipFile(folder / "cities15000.zip") as archive:
        with archive.open("cities15000.txt") as raw:
            for line in io.TextIOWrapper(raw, encoding="utf-8"):
                c = line.rstrip("\n").split("\t")
                name, lat, lon, country, admin1, zone = c[1], float(c[4]), float(c[5]), c[8], c[10], c[17]
                region = regions.get(f"{country}.{admin1}", "")
                if region == name:
                    region = ""
                rows.append((lat, lon, name, region, countries.get(country, country), zone))
    rows.sort()
    for lat, lon, name, region, country, zone in rows:
        cells = [f"{lat:.4f}", f"{lon:.4f}", name, region, country, zone]
        print("\t".join(cell.replace("\t", " ") for cell in cells))


if __name__ == "__main__":
    main()
