#!/usr/bin/env python3
"""Builds a glide typing word list (JSON map of word to weight 128..255).

Vocabulary and spelling (capitalised nouns) come from an AOSP LatinIME "combined" word list, e.g.
de_wordlist.combined.gz from
https://android.googlesource.com/platform/packages/inputmethods/LatinIME/+/refs/heads/main/dictionaries/
(Apache-2.0). Those frequencies come from written text, which ranks everyday words like "bitte" or "danke" far too
low. Optionally a spoken language frequency list ("<word> <count>" per line, e.g. content/2018/de/de_50k.txt of
https://github.com/hermitdave/FrequencyWords, CC-BY-SA-4.0) lifts such words.

Usage: build_glide_wordlist.py <wordlist.combined.gz> <output.json> [--spoken <frequency list>] [--max-words N]
"""
import argparse
import gzip
import json
import math
import re

MIN_WEIGHT = 128
MAX_WEIGHT = 255
MIN_WORD_LENGTH = 2
# A second spelling that differs only in case ("sie" / "Sie") is kept if its frequency is at most this far below
# the most frequent spelling. AOSP frequencies are on a logarithmic scale.
CASE_VARIANT_MAX_FREQUENCY_GAP = 25
# Only the head of the spoken language list is used, its tail is mostly noise (foreign words, typos).
SPOKEN_LIST_MAX_RANK = 30000
# Spoken words unknown to the AOSP list are only added from the very top of the spoken list.
SPOKEN_ONLY_WORD_MAX_RANK = 15000
WORD_PATTERN = re.compile(r"^[A-Za-zÄÖÜäöüß]+$")


def read_combined_wordlist(wordlist_path):
    frequency_by_word = {}
    with gzip.open(wordlist_path, "rt", encoding="utf-8") as wordlist_file:
        for raw_line in wordlist_file:
            stripped_line = raw_line.strip()
            if not stripped_line.startswith("word="):
                continue
            fields = dict(field.split("=", 1) for field in stripped_line.split(",") if "=" in field)
            word = fields["word"]
            flags = fields.get("flags", "")
            if "abbreviation" in flags or "offensive" in flags:
                continue
            if len(word) < MIN_WORD_LENGTH or not WORD_PATTERN.match(word) or word.isupper():
                continue
            frequency_by_word[word] = int(fields["f"])
    return frequency_by_word


def apply_spoken_frequencies(frequency_by_word, spoken_list_path):
    highest_written_frequency = max(frequency_by_word.values())
    words_by_lowercase = {}
    for word in frequency_by_word:
        words_by_lowercase.setdefault(word.lower(), []).append(word)

    with open(spoken_list_path, "rt", encoding="utf-8") as spoken_list_file:
        spoken_entries = [line.split() for line in spoken_list_file if len(line.split()) == 2]
    highest_spoken_count = int(spoken_entries[0][1])

    for spoken_rank, (spoken_word, spoken_count_text) in enumerate(spoken_entries[:SPOKEN_LIST_MAX_RANK], start=1):
        if len(spoken_word) < MIN_WORD_LENGTH or not WORD_PATTERN.match(spoken_word):
            continue
        spoken_frequency = round(
            highest_written_frequency * math.log(int(spoken_count_text)) / math.log(highest_spoken_count)
        )
        known_spellings = words_by_lowercase.get(spoken_word.lower())
        if known_spellings:
            # The spoken list is all lowercase, so every spelling ("essen" / "Essen") is lifted by the same amount
            best_written_frequency = max(frequency_by_word[spelling] for spelling in known_spellings)
            frequency_lift = max(spoken_frequency - best_written_frequency, 0)
            for spelling in known_spellings:
                frequency_by_word[spelling] += frequency_lift
        elif spoken_rank <= SPOKEN_ONLY_WORD_MAX_RANK:
            frequency_by_word[spoken_word] = spoken_frequency


def drop_rare_case_variants(frequency_by_word):
    best_frequency_by_lowercase = {}
    for word, frequency in frequency_by_word.items():
        lowercase_word = word.lower()
        best_frequency_by_lowercase[lowercase_word] = max(best_frequency_by_lowercase.get(lowercase_word, 0), frequency)
    return [
        (word, frequency) for word, frequency in frequency_by_word.items()
        if best_frequency_by_lowercase[word.lower()] - frequency <= CASE_VARIANT_MAX_FREQUENCY_GAP
    ]


def main():
    argument_parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    argument_parser.add_argument("wordlist_path")
    argument_parser.add_argument("output_path")
    argument_parser.add_argument("--spoken", dest="spoken_list_path")
    argument_parser.add_argument("--max-words", dest="max_word_count", type=int, default=100000)
    arguments = argument_parser.parse_args()

    frequency_by_word = read_combined_wordlist(arguments.wordlist_path)
    if arguments.spoken_list_path:
        apply_spoken_frequencies(frequency_by_word, arguments.spoken_list_path)
    entries = drop_rare_case_variants(frequency_by_word)
    entries.sort(key=lambda entry: (-entry[1], entry[0]))
    entries = entries[:arguments.max_word_count]

    highest_frequency = entries[0][1]
    lowest_frequency = entries[-1][1]
    frequency_span = max(highest_frequency - lowest_frequency, 1)
    weight_by_word = {}
    for word, frequency in entries:
        relative_frequency = (frequency - lowest_frequency) / frequency_span
        weight_by_word[word] = round(MIN_WEIGHT + relative_frequency * (MAX_WEIGHT - MIN_WEIGHT))

    with open(arguments.output_path, "w", encoding="utf-8") as output_file:
        json.dump(weight_by_word, output_file, ensure_ascii=False, separators=(", ", ": "))
        output_file.write("\n")
    print(f"{len(weight_by_word)} words, frequency {lowest_frequency}..{highest_frequency}")


if __name__ == "__main__":
    main()
