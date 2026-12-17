#!/usr/bin/env python3
"""Builds the language model of the path alignment glide recognizer for one language.

The model holds a truecased vocabulary with unigram probabilities and the most frequent word pairs (bigrams)
with absolutely discounted probabilities, see GlideLanguageModel.kt for the reader and the file format.

Example:
    python3 build_glide_language_model.py --language de --output de.fglm \\
        --reference-json app/src/main/assets/ime/dict/de.json \\
        --corpus tatoeba:deu_sentences.tsv:2 --corpus leipzig:deu_news_2023_1M-sentences.txt:1 \\
        --held-out held_out_de.txt
"""
import argparse
import collections
import gzip
import json
import math
import re
import struct

TOKEN_PATTERN = re.compile(r"(?P<word>[^\W\d_]+(?:['\u2019][^\W\d_]+)*)|(?P<boundary>[.!?]+|\d+)")
ALLOWED_WORD_PATTERNS = {
    "de": re.compile(r"^[A-Za-zÄÖÜäöüß]+$"),
    "en": re.compile(r"^[A-Za-z]+(?:'[A-Za-z]+)?$"),
}
SENTENCE_START_WORD = "<s>"
HELD_OUT_MODULUS = 150
ABSOLUTE_DISCOUNT = 0.75
MIN_LOG_PROBABILITY_CENTINATS = -32000


def read_corpus_sentences(corpus_kind, corpus_path):
    """Yields (sentence_number, sentence_text) for a Tatoeba export or a Leipzig Corpora sentence file."""
    with open(corpus_path, encoding="utf-8", errors="replace") as corpus_file:
        for sentence_number, corpus_line in enumerate(corpus_file):
            columns = corpus_line.rstrip("\n").split("\t")
            if corpus_kind == "tatoeba" and len(columns) >= 3:
                yield sentence_number, columns[2]
            elif corpus_kind == "leipzig" and len(columns) >= 2:
                yield sentence_number, columns[1]


def split_into_segments(sentence_text):
    """Splits a sentence into word runs; sentence punctuation and numbers end a run."""
    segments = []
    current_segment = []
    for token_match in TOKEN_PATTERN.finditer(sentence_text):
        if token_match.group("word") is not None:
            current_segment.append(token_match.group("word").replace("\u2019", "'"))
        else:
            if current_segment:
                segments.append((current_segment, token_match.group("boundary")[0] in ".!?"))
            current_segment = []
    if current_segment:
        segments.append((current_segment, True))
    return segments


def iterate_training_segments(corpus_specs, held_out_file):
    """Yields (words, starts_sentence, weight); every HELD_OUT_MODULUS-th Tatoeba sentence is set aside."""
    for corpus_kind, corpus_path, corpus_weight in corpus_specs:
        for sentence_number, sentence_text in read_corpus_sentences(corpus_kind, corpus_path):
            if corpus_kind == "tatoeba" and sentence_number % HELD_OUT_MODULUS == 0:
                if held_out_file is not None:
                    held_out_file.write(sentence_text + "\n")
                continue
            starts_sentence = True
            for segment_words, ends_sentence in split_into_segments(sentence_text):
                yield segment_words, starts_sentence, corpus_weight
                starts_sentence = ends_sentence


def lowercase_first_letter(word):
    return word[0].lower() + word[1:]


def main():
    argument_parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawTextHelpFormatter)
    argument_parser.add_argument("--language", required=True, choices=sorted(ALLOWED_WORD_PATTERNS))
    argument_parser.add_argument("--output", required=True)
    argument_parser.add_argument("--corpus", action="append", required=True, help="kind:path:weight")
    argument_parser.add_argument("--reference-json", action="append", default=[], help="JSON object of known words")
    argument_parser.add_argument("--reference-combined", action="append", default=[], help="AOSP *.combined.gz")
    argument_parser.add_argument("--held-out", help="file receiving the sentences that are not trained on")
    argument_parser.add_argument("--damp-word", action="append", default=[], help="word:divisor for corpus artefacts")
    argument_parser.add_argument("--uppercase-divisor", type=float, default=50.0)
    argument_parser.add_argument("--max-words", type=int, default=120000)
    argument_parser.add_argument("--max-bigrams", type=int, default=600000)
    argument_parser.add_argument("--min-known-count", type=float, default=3)
    argument_parser.add_argument("--min-unknown-count", type=float, default=40)
    argument_parser.add_argument("--min-bigram-count", type=float, default=3)
    arguments = argument_parser.parse_args()

    corpus_specs = []
    for corpus_argument in arguments.corpus:
        corpus_kind, corpus_path, corpus_weight = corpus_argument.split(":")
        corpus_specs.append((corpus_kind, corpus_path, float(corpus_weight)))
    damping_divisors = {}
    for damp_argument in arguments.damp_word:
        damped_word, divisor_text = damp_argument.split(":")
        damping_divisors[damped_word] = float(divisor_text)

    reference_words = set()
    for reference_path in arguments.reference_json:
        with open(reference_path, encoding="utf-8") as reference_file:
            reference_words.update(known_word.lower() for known_word in json.load(reference_file))
    for reference_path in arguments.reference_combined:
        with gzip.open(reference_path, "rt", encoding="utf-8") as reference_file:
            for reference_line in reference_file:
                word_match = re.match(r"\s*word=([^,]+),", reference_line)
                if word_match:
                    reference_words.add(word_match.group(1).lower())

    # Pass 1: how often is each spelling used inside a sentence (sentence starts say nothing about the casing)
    inner_counts = collections.Counter()
    held_out_file = open(arguments.held_out, "w", encoding="utf-8") if arguments.held_out else None
    for segment_words, starts_sentence, corpus_weight in iterate_training_segments(corpus_specs, held_out_file):
        for inner_word in segment_words[1:] if starts_sentence else segment_words:
            inner_counts[inner_word] += corpus_weight
    if held_out_file is not None:
        held_out_file.close()

    def truecase_sentence_start(first_word):
        lowercased_word = lowercase_first_letter(first_word)
        if inner_counts.get(lowercased_word, 0) > inner_counts.get(first_word, 0):
            return lowercased_word
        return first_word

    def damped(word, count):
        # Abbreviations in capitals are hardly ever glided, but their short paths lie close to those of many words
        if len(word) > 1 and word.isupper():
            count /= arguments.uppercase_divisor
        return count / damping_divisors.get(word, 1.0)

    # Vocabulary
    allowed_word_pattern = ALLOWED_WORD_PATTERNS[arguments.language]
    vocabulary_counts = {}
    for candidate_word, candidate_count in inner_counts.items():
        candidate_count = damped(candidate_word, candidate_count)
        if len(candidate_word) > 30 or not allowed_word_pattern.match(candidate_word):
            continue
        is_known = candidate_word.lower() in reference_words
        if candidate_count < (arguments.min_known_count if is_known else arguments.min_unknown_count):
            continue
        if len(candidate_word) > 1 and candidate_word.isupper():
            other_spellings_count = (inner_counts.get(candidate_word.lower(), 0)
                                     + inner_counts.get(candidate_word.capitalize(), 0))
            if other_spellings_count >= candidate_count:
                continue
        vocabulary_counts[candidate_word] = candidate_count
    vocabulary_words = sorted(vocabulary_counts, key=lambda word: (-vocabulary_counts[word], word))
    vocabulary_words = [SENTENCE_START_WORD] + vocabulary_words[:arguments.max_words]
    word_ids = {word: word_id for word_id, word in enumerate(vocabulary_words)}
    vocabulary_size = len(vocabulary_words)

    # Pass 2: unigram, context and bigram counts with truecased sentence starts
    unigram_counts = [0.0] * vocabulary_size
    context_counts = [0.0] * vocabulary_size
    bigram_counts = collections.defaultdict(float)
    for segment_words, starts_sentence, corpus_weight in iterate_training_segments(corpus_specs, None):
        previous_word_id = 0 if starts_sentence else -1
        for word_position, segment_word in enumerate(segment_words):
            if word_position == 0 and starts_sentence:
                segment_word = truecase_sentence_start(segment_word)
            word_weight = damped(segment_word, corpus_weight)
            word_id = word_ids.get(segment_word, -1)
            if word_id >= 0:
                unigram_counts[word_id] += word_weight
            if previous_word_id >= 0:
                context_counts[previous_word_id] += word_weight
                if word_id >= 0:
                    bigram_counts[previous_word_id * vocabulary_size + word_id] += word_weight
            previous_word_id = word_id

    total_unigram_count = sum(unigram_counts)
    kept_bigrams = [(bigram_key, bigram_count) for bigram_key, bigram_count in bigram_counts.items()
                    if bigram_count >= arguments.min_bigram_count]
    kept_bigrams.sort(key=lambda bigram: -bigram[1])
    kept_bigrams = kept_bigrams[:arguments.max_bigrams]
    kept_bigrams.sort(key=lambda bigram: bigram[0])

    def to_centinats(probability):
        if probability <= 0:
            return MIN_LOG_PROBABILITY_CENTINATS
        return max(MIN_LOG_PROBABILITY_CENTINATS, min(0, round(math.log(probability) * 100)))

    kept_probability_mass = [0.0] * vocabulary_size
    bigram_entries = []
    for bigram_key, bigram_count in kept_bigrams:
        previous_word_id, word_id = divmod(bigram_key, vocabulary_size)
        discounted_probability = (bigram_count - ABSOLUTE_DISCOUNT) / context_counts[previous_word_id]
        kept_probability_mass[previous_word_id] += discounted_probability
        bigram_entries.append((previous_word_id, word_id, to_centinats(discounted_probability)))

    with open(arguments.output, "wb") as output_file:
        output_file.write(b"FGLM")
        output_file.write(struct.pack(">iii", 1, vocabulary_size, len(bigram_entries)))
        for word_id, vocabulary_word in enumerate(vocabulary_words):
            encoded_word = vocabulary_word.encode("utf-8")
            unigram_probability = unigram_counts[word_id] / total_unigram_count
            backoff_weight = max(1e-4, 1.0 - kept_probability_mass[word_id])
            output_file.write(struct.pack(">H", len(encoded_word)))
            output_file.write(encoded_word)
            output_file.write(struct.pack(">hh", to_centinats(unigram_probability), to_centinats(backoff_weight)))
        bigram_start_offsets = [0] * (vocabulary_size + 1)
        for previous_word_id, _, _ in bigram_entries:
            bigram_start_offsets[previous_word_id + 1] += 1
        for word_id in range(vocabulary_size):
            bigram_start_offsets[word_id + 1] += bigram_start_offsets[word_id]
        output_file.write(struct.pack(f">{vocabulary_size + 1}i", *bigram_start_offsets))
        for _, word_id, log_probability_centinats in bigram_entries:
            output_file.write(struct.pack(">ih", word_id, log_probability_centinats))

    print(f"vocabulary: {vocabulary_size - 1} words, bigrams: {len(bigram_entries)} "
          f"(of {len(bigram_counts)} seen), tokens: {total_unigram_count:.0f}")
    print("most frequent:", " ".join(vocabulary_words[1:31]))


if __name__ == "__main__":
    main()
