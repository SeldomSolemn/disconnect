#!/usr/bin/env python3
"""Checks that text can be read in every theme: WCAG contrast of 4.5 or more, light, dark and pure black.

Reads the colours from res/values*/colors.xml and Theme.java. The wallpaper theme is not covered: its colours
come from the phone."""
import pathlib
import re
import sys

HERE = pathlib.Path(__file__).resolve().parent
ROLES = ["bg", "surface", "surface2", "border", "text", "muted", "accent", "on_accent", "user_bubble", "code_bg"]
CODE = ["hl_key", "hl_str", "hl_com", "hl_num", "hl_fn", "hl_type"]


def luminance(rgb):
    part = [c / 255 / 12.92 if c / 255 <= 0.03928 else ((c / 255 + 0.055) / 1.055) ** 2.4 for c in rgb]
    return 0.2126 * part[0] + 0.7152 * part[1] + 0.0722 * part[2]


def contrast(a, b):
    hi, lo = sorted((luminance(a), luminance(b)), reverse=True)
    return (hi + 0.05) / (lo + 0.05)


def rgb(text):
    return tuple(int(text[-6:][i:i + 2], 16) for i in (0, 2, 4))


def resources(folder):
    xml = (HERE / "res" / folder / "colors.xml").read_text()
    return {n: rgb(v) for n, v in re.findall(r'<color name="(\w+)">#(\w+)</color>', xml)}


def darker(c, by):
    return tuple(round(x * (1 - by)) for x in c)


light = resources("values")
dark = {**light, **resources("values-night")}
themes = {"Indigo": ({}, {})}
java = (HERE / "src/com/seldomsolemn/disconnect/Theme.java").read_text()
for name, body in re.findall(r"static final int\[\]\[\] (\w+) = \{(.*?)\};", java, re.S):
    rows = [re.findall(r"0xFF(\w{6})", row) for row in re.findall(r"\{([^{}]+)\}", body)]
    if len(rows) != 2 or any(len(row) != len(ROLES) for row in rows):
        sys.exit(f"cannot read the colours of {name}")
    themes[name.capitalize()] = tuple(dict(zip(ROLES, map(rgb, row))) for row in rows)

pairs = [(t, s) for t in ("text", "muted", "accent") for s in ("bg", "surface", "surface2")]
pairs += [(t, s) for t in ("danger", "warn") for s in ("bg", "surface", "surface2")]
pairs += [("on_accent", "accent"), ("text", "user_bubble"), ("text", "code_bg"), ("muted", "code_bg")]
pairs += [(t, "code_bg") for t in CODE]
bad = checked = 0
for name, (day, night) in themes.items():
    black = {**dark, **night}
    black.update(bg=(0, 0, 0), code_bg=darker(black["code_bg"], 0.5), surface=darker(black["surface"], 0.45),
                 surface2=darker(black["surface2"], 0.2))
    for mode, colours in (("light", {**light, **day}), ("dark", {**dark, **night}), ("black", black)):
        for text, ground in pairs:
            checked += 1
            value = contrast(colours[text], colours[ground])
            if value < 4.5:
                bad += 1
                print(f"{name} {mode}: {text} on {ground} {value:.2f}")
print(f"Contrast check: {len(themes)} themes, {checked} pairs, {bad} below 4.5")
sys.exit(bad > 0)
