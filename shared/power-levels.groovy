// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Shared block: a power meter's readings as settled levels. A level is taken only from a
// reading that has held for the settle time, so surges and ramps never show as a level.
// Pure: arguments in, values out, so an app's off-hub core tests run it unchanged.
// See shared/README.md.
// block-version: 1
// requires-import: groovy.transform.CompileStatic

@CompileStatic
BigDecimal numOrNull(Object o) {
    if (o instanceof Number) return new BigDecimal(o.toString())
    if (o instanceof String && ((String) o).trim().isBigDecimal()) return new BigDecimal(((String) o).trim())
    return null
}

// A reading equal to the one held does not restart its hold: a repeat (a refresh) confirms it.
@CompileStatic
Map takeReading(Map last, BigDecimal v, long t) {
    if (last != null && numOrNull(last.v) == v) return last
    return [v: v, t: t]
}

// The state a reading falls in, or null above the ceiling. A reading inside the current state's
// band widened by the hysteresis keeps the current state.
@CompileStatic
String classify(BigDecimal w, List<Map> states, BigDecimal ceiling, BigDecimal hyst, String cur) {
    if (ceiling != null && w > ceiling) return null
    int j = states.findIndexOf { Map s -> s.name == cur }
    if (j >= 0) {
        BigDecimal lo = j == 0 ? null : (numOrNull(states[j].from) - hyst)
        BigDecimal hi = j == states.size() - 1 ? null : (numOrNull(states[j + 1].from) + hyst)
        if ((lo == null || w >= lo) && (hi == null || w < hi)) return cur
    }
    int i = 0
    for (int k = 1; k < states.size(); k++) if (w >= numOrNull(states[k].from)) i = k
    return states[i].name as String
}

// The power meter reports when its reading changes by a set step (send-on-delta), so the last
// reading stands until the next one. A reading that has held for settleMs is steady and sets the
// state; surges and ramps are replaced before they settle. A reading above the ceiling sets
// 'unknown' once it has held for unknownMs.
// last: [v: watts, t: epoch ms] or null. Returns [cur: state name or null, wakeAt: epoch ms or null].
@CompileStatic
Map stepState(String cur, Map last, Map cfg, long now) {
    if (last == null) return [cur: cur, wakeAt: null]
    long t = last.t as long
    String cls = classify(numOrNull(last.v), cfg.states as List<Map>, cfg.ceiling as BigDecimal,
                          (cfg.hyst ?: 0G) as BigDecimal, cur)
    long need = cls == null ? (cfg.unknownMs as long) : (cfg.settleMs as long)
    if (now - t < need) return [cur: cur, wakeAt: t + need]
    return [cur: cls ?: 'unknown', wakeAt: null]
}
