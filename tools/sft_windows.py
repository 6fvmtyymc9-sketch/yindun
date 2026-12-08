"""Shared window boundaries and aggregation for inference and offline scoring."""

SAMPLE_RATE = 16_000
WINDOW_SECONDS = 30
DEFAULT_HOP = 20
THRESHOLD = 0.85
METHODS = ("first", "max", "top2mean", "consec2", "noisyor")


def window_bounds(length, hop=DEFAULT_HOP, limit=None):
    step = hop * SAMPLE_RATE
    width = WINDOW_SECONDS * SAMPLE_RATE
    if not 1 <= hop <= WINDOW_SECONDS:
        raise ValueError("hop must be within 1..30 seconds")
    start = count = 0
    while start < length and (limit is None or count < limit):
        end = min(start + width, length)
        yield start, end
        if end == length:
            break
        start += step
        count += 1


def voiced_windows(audio, hop, limit, voiced_sec, minimum):
    for start, end in window_bounds(len(audio), hop, limit):
        chunk = audio[start:end]
        if voiced_sec(chunk) >= minimum:
            yield start, end, chunk


def aggregate(rows, method, hop=DEFAULT_HOP, scale=1.0):
    if method == "first":
        return rows[0]["p"] if rows and rows[0]["t0"] == 0 else None
    values = [row["p"] for row in rows if row["p"] is not None]
    if not values:
        return None
    if method == "max":
        return max(values)
    if method == "top2mean":
        top = sorted(values, reverse=True)[:2]
        return sum(top) / len(top)
    if method == "consec2":
        pairs = [
            min(a["p"], b["p"])
            for a, b in zip(rows, rows[1:])
            if b["t0"] - a["t0"] == hop and a["p"] is not None and b["p"] is not None
        ]
        return max(pairs, default=0.0)
    if method == "noisyor":
        clean = 1.0
        for p in values:
            clean *= 1 - p
        return min(1.0, scale * (1 - clean))
    raise ValueError(f"unknown aggregation: {method}")


def can_stop(rows, method, hop=DEFAULT_HOP, scale=1.0):
    """Stop only when no remaining score can change the returned probability."""
    if method == "first":
        return bool(rows)
    p = aggregate(rows, method, hop, scale)
    if method == "noisyor":
        return p is not None and p >= min(1.0, scale)
    return p == 1.0 and (method != "top2mean" or sum(row["p"] == 1.0 for row in rows) >= 2)
