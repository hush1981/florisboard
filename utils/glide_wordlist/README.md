# Glide typing word lists

`build_glide_wordlist.py` builds the word list that glide typing uses for a language
(`app/src/main/assets/ime/dict/<language>.json`, word -> weight 128..255).

Sources of the German list `de.json`:

- AOSP LatinIME dictionary `de_wordlist.combined.gz` (Apache-2.0)
- Spoken-language frequencies `de_50k.txt` from https://github.com/hermitdave/FrequencyWords
  (content licensed CC-BY-SA-4.0), used to lift everyday words

Usage:

    python3 build_glide_wordlist.py de_wordlist.combined.gz de.json --spoken de_50k.txt --max-words 100000
