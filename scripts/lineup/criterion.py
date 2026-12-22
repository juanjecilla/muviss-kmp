#!/usr/bin/env python3
"""Writes website/public/lineup/sets/criterion.json from Wikidata (EPIC 57, #1135).

The list is every item with a Criterion spine number (P12279) and a TMDB id (P4947 movie, P4983 TV), sorted by
spine. Wikidata is CC0; nothing is read from criterion.com. No credential is needed.

Box sets are left out: an item with no TMDB id, and one that Wikidata knows only as a series, trilogy or compilation
even though it points at one of its films. A TV id is one title on TMDB, so it stays. Run it, read what it says it dropped, then check the result with
`scripts/lineup/validate.sh --live`.

Usage: scripts/lineup/criterion.py [--input RESPONSE.json] [--output SET.json]
"""
import argparse
import json
import os
import sys
import urllib.parse
import urllib.request

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
OUTPUT = os.path.join(ROOT, "website/public/lineup/sets/criterion.json")
ENDPOINT = "https://query.wikidata.org/sparql"

QUERY = """
SELECT ?item ?itemLabel ?spine ?movie ?tv (GROUP_CONCAT(DISTINCT ?class; separator=" ") AS ?classes) WHERE {
  ?item p:P12279 ?statement.
  ?statement ps:P12279 ?spine; wikibase:rank ?rank.
  FILTER(?rank != wikibase:DeprecatedRank)
  OPTIONAL { ?item wdt:P4947 ?movie }
  OPTIONAL { ?item wdt:P4983 ?tv }
  OPTIONAL { ?item wdt:P31 ?class }
  SERVICE wikibase:label { bd:serviceParam wikibase:language "en". ?item rdfs:label ?itemLabel. }
}
GROUP BY ?item ?itemLabel ?spine ?movie ?tv
"""

FILM = "Q11424"
# film series, film trilogy, tetralogy, hexalogy, film compilation
SETS = {"Q24856", "Q13593818", "Q1443637", "Q2656974", "Q101973724"}

# Ids Wikidata gives that must not ship, with why. A fix belongs in Wikidata; this holds until it lands.
EXCLUDED = {}

# A result this much smaller than the file it replaces is a broken query, not a smaller collection.
SMALLEST_SHARE = 0.9


def fetch():
    url = ENDPOINT + "?" + urllib.parse.urlencode({"query": QUERY})
    headers = {"Accept": "application/sparql-results+json", "User-Agent": "lineup-set-generator/1.0"}
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=120) as response:
        return json.load(response)


def build(response):
    """The set's items in spine order, and one line per Wikidata item left out."""
    rows = {}
    for binding in response["results"]["bindings"]:
        value = {name: field["value"] for name, field in binding.items()}
        rows.setdefault(value["item"].rsplit("/", 1)[-1], []).append(value)

    spines, dropped = {}, []
    for qid, values in rows.items():
        label = f"{values[0].get('itemLabel', qid)} ({qid})"
        spine = min(int(v["spine"]) for v in values)
        classes = {uri.rsplit("/", 1)[-1] for v in values for uri in v.get("classes", "").split()}
        movies = sorted(int(v["movie"]) for v in values if v.get("movie"))
        shows = sorted(int(v["tv"]) for v in values if v.get("tv"))
        # One title per item. A film with a TV id as well is still the film.
        title = ("movie", movies[0]) if movies else ("tv", shows[0]) if shows else None
        if title is None:
            dropped.append(f"spine {spine}: {label}: no TMDB id")
        elif title[0] == "movie" and classes & SETS and FILM not in classes:
            dropped.append(f"spine {spine}: {label}: a set of films")
        elif title in EXCLUDED:
            dropped.append(f"spine {spine}: {label}: {EXCLUDED[title]}")
        else:
            spines[title] = min(spine, spines.get(title, spine))

    items = sorted((spine, media_type, tmdb_id) for (media_type, tmdb_id), spine in spines.items())
    return [{"mediaType": t, "tmdbId": i, "spine": s} for s, t, i in items], sorted(dropped)


def render(items):
    """One title per line, so a monthly change reads as the titles that moved."""
    lines = ",\n".join("    " + json.dumps(item) for item in items)
    return f'{{\n  "schemaVersion": 1,\n  "items": [\n{lines}\n  ]\n}}\n'


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--input", help="a saved Wikidata response, instead of asking")
    parser.add_argument("--output", default=OUTPUT)
    args = parser.parse_args()

    if args.input:
        with open(args.input, encoding="utf-8") as file:
            response = json.load(file)
    else:
        response = fetch()
    items, dropped = build(response)

    held = 0
    if os.path.isfile(args.output):
        with open(args.output, encoding="utf-8") as file:
            held = len(json.load(file)["items"])
    if not items or len(items) < held * SMALLEST_SHARE:
        sys.exit(f"{len(items)} titles, against {held} in {args.output}: not written")

    os.makedirs(os.path.dirname(args.output), exist_ok=True)
    with open(args.output, "w", encoding="utf-8") as file:
        file.write(render(items))
    for line in dropped:
        print(f"left out: {line}")
    print(f"{len(items)} titles written to {args.output}, {len(dropped)} left out")


if __name__ == "__main__":
    main()
