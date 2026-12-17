# Glide typing word lists

`build_glide_wordlist.py` builds the word list that glide typing uses for a language
(`app/src/main/assets/ime/dict/<language>.json`, word -> weight 128..255).

Sources of the German list `de.json`:

- AOSP LatinIME dictionary `de_wordlist.combined.gz` (Apache-2.0)
- Spoken-language frequencies `de_50k.txt` from https://github.com/hermitdave/FrequencyWords
  (content licensed CC-BY-SA-4.0), used to lift everyday words

Usage:

    python3 build_glide_wordlist.py de_wordlist.combined.gz de.json --spoken de_50k.txt --max-words 100000

## Language models of the path alignment recognizer

`build_glide_language_model.py` builds `app/src/main/assets/ime/glide/<language>.fglm`: a truecased vocabulary
with word probabilities and the most frequent word pairs. Sources of the German and English models:

- Sentences from Tatoeba, https://tatoeba.org (CC-BY 2.0 FR), exports `deu_sentences.tsv` / `eng_sentences.tsv`
- Leipzig Corpora Collection, https://wortschatz.uni-leipzig.de (CC BY 4.0): `deu_news_2023_1M`,
  `deu-de_web_2021_1M`, `eng_news_2023_1M`, `eng_wikipedia_2016_1M`

Every 150th Tatoeba sentence is left out of the models; a sample of those is used by
`PathAlignmentDecoderTest` (`app/src/test/resources/glide/`).

    python3 build_glide_language_model.py --language de --output de.fglm \
        --reference-json ../../app/src/main/assets/ime/dict/de.json --reference-combined de_wordlist.combined.gz \
        --corpus tatoeba:deu_sentences.tsv:2 --corpus leipzig:deu_news_2023_1M-sentences.txt:1 \
        --corpus leipzig:deu-de_web_2021_1M-sentences.txt:1 \
        --damp-word Tom:30 --damp-word Toms:30 --damp-word Maria:30 --max-words 130000
