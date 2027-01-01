// SPDX-License-Identifier: GPL-3.0-only
// Adapted from kyoro1123/Baybook, app/src/main/cpp (08f3acbe16ff38150d1826379477c64141d25bfe).
// WildString changes: Android CPU-only, isolated builds and per-paragraph JNI.

#pragma once

#include <jni.h>
#include <sched.h>

#include <algorithm>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

#include "zonos3-text.h"

// JNI's modified UTF-8 cannot encode supplementary Han characters as standard UTF-8.
inline std::u32string java_text(JNIEnv * env, jstring value) {
    std::vector<jchar> units(env->GetStringLength(value));
    if (units.empty()) return {};
    env->GetStringRegion(value, 0, units.size(), units.data());
    std::u32string text;
    for (size_t i = 0; i < units.size(); ++i) {
        uint32_t c = units[i];
        if (c >= 0xd800 && c < 0xdc00 && i + 1 < units.size() && units[i + 1] >= 0xdc00 && units[i + 1] < 0xe000) {
            c = 0x10000 + ((c - 0xd800) << 10) + (units[++i] - 0xdc00);
        }
        text.push_back(c);
    }
    return text;
}

inline std::string utf8(JNIEnv * env, jstring value) {
    return utf8_from_u32(java_text(env, value));
}

// Prefer sentence boundaries, then clause or word boundaries. A hard cut still
// falls between Unicode code points, including in books without spaces.
inline std::vector<std::u32string_view> passages(std::u32string_view text, size_t limit) {
    std::vector<std::u32string_view> parts;
    while (!text.empty()) {
        size_t count = std::min(text.size(), limit);
        if (count < text.size()) {
            for (auto delimiters : {U"。！？.!?\n", U"；，、,; \t"}) {
                const auto split = text.find_last_of(delimiters, count - 1);
                if (split != text.npos && split >= count / 2) {
                    count = split + 1;
                    break;
                }
            }
        }
        auto part = text.substr(0, count);
        if (!std::all_of(part.begin(), part.end(), is_py_space)) parts.push_back(part);
        text.remove_prefix(count);
    }
    if (parts.empty()) throw std::runtime_error("Empty paragraph");
    return parts;
}

// Android may reduce a process's cpuset while the screen is off. Extra ggml
// workers would leave a whole batch waiting at its barriers.
inline int fit_threads(int requested) {
    cpu_set_t cores;
    if (sched_getaffinity(0, sizeof(cores), &cores) == 0) requested = std::min(requested, CPU_COUNT(&cores));
    return std::max(1, requested);
}
