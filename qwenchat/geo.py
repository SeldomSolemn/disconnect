"""Naming where a position is, without asking anyone: the nearest town in a list that comes with the code.

data/cities.tsv holds the places with more than 15,000 people (from GeoNames, CC BY 4.0; data/make_cities.py
builds it). Nothing here uses the network.
"""

import bisect
import datetime
import math
import threading
import zoneinfo
from pathlib import Path

FILE = Path(__file__).parent / "data" / "cities.tsv"
_lock = threading.Lock()
_places = None  # [(lat, lon, name, region, country, zone)], sorted by latitude
_lats = None


def _load():
    global _places, _lats
    with _lock:
        if _places is None:
            places = []
            try:
                with open(FILE, encoding="utf-8") as fh:
                    for line in fh:
                        cells = line.rstrip("\n").split("\t")
                        if len(cells) == 6:
                            places.append((float(cells[0]), float(cells[1]), *cells[2:]))
            except (OSError, ValueError):
                places = []
            places.sort()
            _places, _lats = places, [place[0] for place in places]
    return _places


def available():
    return bool(_load())


def _km(lat1, lon1, lat2, lon2):
    p1, p2 = math.radians(lat1), math.radians(lat2)
    a = math.sin((p2 - p1) / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(math.radians(lon2 - lon1) / 2) ** 2
    return 12742.0 * math.asin(min(1.0, math.sqrt(a)))


def nearest(lat, lon):
    """{"name", "region", "country", "zone", "km"} of the listed place closest to the position, or None."""
    places = _load()
    if not places:
        return None
    best, best_km = None, float("inf")
    span = 1.0  # degrees of latitude to look in; widened until what was found is closer than the edge of the band
    while True:
        low, high = bisect.bisect_left(_lats, lat - span), bisect.bisect_right(_lats, lat + span)
        for place in places[low:high]:
            km = _km(lat, lon, place[0], place[1])
            if km < best_km:
                best, best_km = place, km
        if best_km <= span * 111.0 or (low == 0 and high == len(places)):
            break
        span *= 3
    return {"name": best[2], "region": best[3], "country": best[4], "zone": best[5], "km": best_km}


def local_time(zone, now=None):
    """"Monday 2026-12-14 17:31" in that time zone, or None when the zone is not known here."""
    try:
        moment = (now or datetime.datetime.now(datetime.timezone.utc)).astimezone(zoneinfo.ZoneInfo(zone))
    except (zoneinfo.ZoneInfoNotFoundError, ValueError, OSError):
        return None
    return moment.strftime("%A %Y-%m-%d %H:%M")


def _span(seconds):
    if seconds < 90:
        return "less than two minutes"
    if seconds < 5400:
        return f"{round(seconds / 60)} minutes"
    if seconds < 172800:
        return f"{round(seconds / 3600)} hours"
    return f"{round(seconds / 86400)} days"


def describe(fix, exact=False, now=None):
    """What the model is told about a position the phone gave: {"lat", "lon", "accuracy" (m), "age" (s), "zone"}.

    Without `exact` it gets the nearest listed place and the time zone, not the coordinates.
    """
    lat, lon = fix["lat"], fix["lon"]
    place = nearest(lat, lon)
    lines = []
    if place:
        name = ", ".join(part for part in (place["name"], place["region"], place["country"]) if part)
        km = place["km"]
        if km < 8:
            lines.append(f"The user is in or near {name}.")
        elif km < 150:
            lines.append(f"The user is about {round(km)} km from {name}, the nearest larger place.")
        else:
            lines.append(f"The user is far from any larger place; the nearest is {name}, about {round(km, -1):.0f} km away.")
    # the phone knows its own time zone; the nearest place's is the fallback, and only when that place is near
    zone = fix.get("zone") if local_time(fix.get("zone") or "", now) else place["zone"] if place and place["km"] < 150 else None
    if zone:
        clock = local_time(zone, now)
        lines.append(f"Time zone: {zone}" + (f"; local time there now: {clock}." if clock else "."))
    if exact or not place:
        digits = 5 if exact else 1
        lines.append(f"Coordinates: {lat:.{digits}f}, {lon:.{digits}f}" + ("" if exact else " (rounded)") + ".")
    notes = []
    age, accuracy = fix.get("age"), fix.get("accuracy")
    if isinstance(age, (int, float)) and age >= 120:
        notes.append(f"the position is {_span(age)} old")
    if exact and isinstance(accuracy, (int, float)) and accuracy > 0:
        notes.append(f"accurate to about {round(accuracy)} m" if accuracy < 1000 else f"accurate to about {accuracy / 1000:.0f} km")
    if notes:
        lines.append(("; ".join(notes) + ".").capitalize())
    return "\n".join(lines)
