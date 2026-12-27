// Inkpad++ (GPLv3): the time one search with upstream's Boost regex engine may take.
//
// Some patterns try nearly every way to split a run of characters: over 20,000 blanks the function list's pattern for C
// took a minute, and the editor hangs meanwhile. scripts/deps/regex-patches makes every step of the document iterators
// count, and every few thousand steps the clock is looked at. A search that is over its time throws, so FindText answers
// -3, as it does for a pattern that is too complex.
//
// How long: a second, and half of one more for every megabyte of text the search has got through. A scan of a huge
// document keeps earning time; a search that is stuck at one place does not. On a Mac ordinary patterns need up to 0.06 s
// a megabyte, which leaves room for a phone eight times slower.
//
// Searches run on one thread, as g_exceptionMessage already requires.
#ifndef INKPAD_REGEX_DEADLINE_H
#define INKPAD_REGEX_DEADLINE_H

#include <algorithm>
#include <chrono>
#include <stdexcept>

#include "Position.h"

struct RegexTooSlow : std::runtime_error {
	RegexTooSlow() : std::runtime_error("The search took too long") {}
};

/// Lives as long as one search.
class RegexDeadline {
	using Clock = std::chrono::steady_clock;
	static constexpr int stepsPerLook = 4096;
	static inline int stepsLeft = stepsPerLook;
	/// Off between searches: a replacement text is made with the last match's iterators.
	static inline bool running = false;
	static inline Clock::time_point started;
	static inline Sci::Position from = 0;
	static inline Sci::Position reached = 0;

	static void Look(Sci::Position at) {
		stepsLeft = stepsPerLook;
		if (!running)
			return;
		reached = std::max(reached, at);
		const auto limit = std::chrono::seconds(1) + std::chrono::microseconds((reached - from) / 2);
		if (Clock::now() - started > limit) {
			running = false;   // Boost cleans up with the same iterators
			throw RegexTooSlow();
		}
	}

public:
	explicit RegexDeadline(Sci::Position start) {
		from = reached = start;
		started = Clock::now();
		stepsLeft = stepsPerLook;
		running = true;
	}
	~RegexDeadline() { running = false; }
	RegexDeadline(const RegexDeadline &) = delete;
	RegexDeadline &operator=(const RegexDeadline &) = delete;

	/// A document iterator read or moved at this position.
	static void Step(Sci::Position at) {
		if (--stepsLeft <= 0)
			Look(at);
	}
};

#endif
