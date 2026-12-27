#!/usr/bin/env python3
"""
HandMotion AI — offline validation of the gesture-recognition core.

Mirrors the Kotlin implementation (ml/FeatureExtractor.kt, ml/GestureClassifier.kt,
ml/SequenceMatcher.kt) so the algorithm can be verified without a JVM.

Generates synthetic 21-landmark hand sequences for several user-invented gestures
(static poses + movements), trains a template classifier, and measures:
  - recognition accuracy on held-out samples
  - leave-one-out cross-validation accuracy (honest estimate, NOT training accuracy)
  - false-positive rate on unrelated gestures
  - per-frame / per-sequence latency
"""
import math, random, time, sys

random.seed(42)
N_LM = 21
T = 32  # resampled sequence length

# ---------------------------------------------------------------- synthetic hand
# Joint layout: 0 wrist; thumb 1-4; index 5-8; middle 9-12; ring 13-16; pinky 17-20
FINGERS = [(1, 2, 3, 4), (5, 6, 7, 8), (9, 10, 11, 12), (13, 14, 15, 16), (17, 18, 19, 20)]
TIPS = [4, 8, 12, 16, 20]

def make_pose(curls, spread=1.0, thumb_out=0.6):
    """curls: list of 5 curl amounts 0=open..1=fist. Returns 21 (x,y) joints, wrist at origin, hand pointing up (-y)."""
    pts = [(0.0, 0.0)]
    # thumb: base to the left, angled
    bx, by = -0.35 * spread, -0.15
    seg = [0.28, 0.24, 0.20]
    ang = math.radians(-115 + thumb_out * 40)
    x, y = bx, by
    pts.append((x, y))
    for i, s in enumerate(seg):
        x += s * math.cos(ang); y += s * math.sin(ang)
        pts.append((x, y))
        ang += curls[0] * math.radians(55)  # curl inward
    # fingers: bases along an arc
    bases = [(-0.30, -0.55), (-0.10, -0.62), (0.10, -0.60), (0.28, -0.52)]
    lens = [(0.30, 0.26, 0.20), (0.34, 0.28, 0.22), (0.30, 0.25, 0.20), (0.24, 0.20, 0.16)]
    for f in range(4):
        x, y = bases[f][0] * spread, bases[f][1]
        pts.append((x, y))
        a = math.radians(-90 + (f - 1.5) * 7 * spread)
        for s in lens[f]:
            x += s * math.cos(a); y += s * math.sin(a)
            pts.append((x, y))
            a += curls[f + 1] * math.radians(62)
    return pts

POSES = {
    "open_palm":  make_pose([0.0, 0.0, 0.0, 0.0, 0.0]),
    "fist":       make_pose([1.0, 1.0, 1.0, 1.0, 1.0]),
    "pinch":      make_pose([0.55, 0.85, 0.9, 0.95, 0.95], thumb_out=1.0),
    "point":      make_pose([0.9, 0.0, 1.0, 1.0, 1.0]),
    "thumbs_up":  make_pose([0.0, 1.0, 1.0, 1.0, 1.0], thumb_out=1.0),
    "peace":      make_pose([0.9, 0.0, 0.0, 1.0, 1.0]),
}

def transform(pts, tx, ty, scale, rot_deg):
    r = math.radians(rot_deg); c, s = math.cos(r), math.sin(r)
    return [((x * c - y * s) * scale + tx, (x * s + y * c) * scale + ty) for x, y in pts]

def gen_sequence(kind, n_frames=None, noise=0.012):
    """kind: ('hold', pose) | ('swipe', pose, dx, dy) | ('circle', pose) | ('open_close',)"""
    n = n_frames or random.randint(18, 40)
    frames = []
    base = transform(POSES[kind[1]] if len(kind) > 1 and kind[1] in POSES else POSES["open_palm"],
                     random.uniform(0.3, 0.7), random.uniform(0.4, 0.7),
                     random.uniform(0.7, 1.3), random.uniform(-25, 25))
    for i in range(n):
        t = i / max(1, n - 1)
        if kind[0] == "hold":
            pts = base
        elif kind[0] == "swipe":
            dx, dy = kind[2], kind[3]
            pts = [(x + dx * t, y + dy * t) for x, y in base]
        elif kind[0] == "circle":
            pts = [(x + 0.12 * math.cos(t * 2 * math.pi), y + 0.12 * math.sin(t * 2 * math.pi)) for x, y in base]
        elif kind[0] == "open_close":
            c = abs(math.sin(t * math.pi))  # 0 -> 1 -> 0
            pts = transform(make_pose([c] * 5), base[0][0], base[0][1] + 0.5, 1.0, 0)
        else:
            pts = base
        noisy = [(x + random.gauss(0, noise), y + random.gauss(0, noise)) for x, y in pts]
        frames.append([(x, y, 0.0) for x, y in noisy])
    return frames

# ---------------------------------------------------------------- feature extraction (mirrors Kotlin)
def angle(a, b, c):
    v1 = (a[0] - b[0], a[1] - b[1]); v2 = (c[0] - b[0], c[1] - b[1])
    n1 = math.hypot(*v1) or 1e-9; n2 = math.hypot(*v2) or 1e-9
    cosv = max(-1.0, min(1.0, (v1[0] * v2[0] + v1[1] * v2[1]) / (n1 * n2)))
    return math.acos(cosv)

def frame_features(frame, prev_wrist, dt):
    """frame: 21 (x,y,z). Returns 67-dim feature vector."""
    wx, wy = frame[0][0], frame[0][1]
    mx, my = frame[9][0], frame[9][1]
    axis_len = math.hypot(mx - wx, my - wy) or 1e-9
    # canonical rotation: wrist->middle_mcp points up (0,-1)
    ang = math.atan2(my - wy, mx - wx) - math.atan2(-1.0, 0.0)
    c, s = math.cos(-ang), math.sin(-ang)
    canon = []
    for (x, y, z) in frame:
        dx, dy = (x - wx) / axis_len, (y - wy) / axis_len
        canon.append((dx * c - dy * s, dx * s + dy * c))
    # Per-feature weights: discriminative scalar features (distances/angles) are
    # up-weighted so they are not diluted by the 42 joint coordinates.
    f = []
    for (x, y) in canon:
        f += [x, y]                                   # 42 pose (w=1.0)
    for t in TIPS:                                    # 5 fingertip distances (w=2.0)
        f.append(2.0 * math.hypot(canon[t][0], canon[t][1]))
    for i in range(5):                                # 10 pairwise fingertip distances (w=2.0)
        for j in range(i + 1, 5):
            a, b = canon[TIPS[i]], canon[TIPS[j]]
            f.append(2.0 * math.hypot(a[0] - b[0], a[1] - b[1]))
    for (a, b, cc) in [(1, 2, 3), (5, 6, 7), (9, 10, 11), (13, 14, 15), (17, 18, 19)]:
        f.append(1.5 * angle(canon[a], canon[b], canon[cc]))  # 5 flexion angles (w=1.5)
    f.append(3.0 * math.hypot(canon[4][0] - canon[8][0], canon[4][1] - canon[8][1]))   # thumb-index (w=3)
    f.append(3.0 * math.hypot(canon[4][0] - canon[12][0], canon[4][1] - canon[12][1]))  # thumb-middle (w=3)
    # motion channel (image space, scale-normalized)
    if prev_wrist is not None and dt > 0:
        vx = (wx - prev_wrist[0]) / axis_len / dt
        vy = (wy - prev_wrist[1]) / axis_len / dt
    else:
        vx = vy = 0.0
    f += [vx, vy]                                     # 2 wrist velocity
    f.append(math.hypot(vx, vy))                      # 1 speed magnitude
    return f

def _unit(v):
    n = math.sqrt(sum(x * x for x in v))
    return [x / n for x in v] if n > 1e-9 else [0.0] * len(v), n

def extract_sequence(frames, timestamps=None):
    """Resample to T frames; return (pose_vec, motion_vec, global_vec), each unit-normalized.

    Channels are normalized separately so motion cannot be drowned out by pose.
    """
    n = len(frames)
    if timestamps is None:
        timestamps = [i * 33.0 for i in range(n)]
    resampled = []
    for k in range(T):
        pos = k * (n - 1) / (T - 1) if T > 1 else 0
        i0 = int(math.floor(pos)); i1 = min(n - 1, i0 + 1); frac = pos - i0
        fr = []
        for lm in range(N_LM):
            a, b = frames[i0][lm], frames[i1][lm]
            fr.append((a[0] + (b[0] - a[0]) * frac, a[1] + (b[1] - a[1]) * frac, a[2] + (b[2] - a[2]) * frac))
        resampled.append(fr)
    pose, vel, traj = [], [], []
    prev = None
    w0 = (resampled[0][0][0], resampled[0][0][1])
    scale0 = math.hypot(resampled[0][9][0] - w0[0], resampled[0][9][1] - w0[1]) or 1e-9
    for k, fr in enumerate(resampled):
        if k > 0:
            i_now = min(n - 1, int(round(k * (n - 1) / (T - 1))))
            i_prev = max(0, int(round((k - 1) * (n - 1) / (T - 1))))
            dt = (timestamps[i_now] - timestamps[i_prev]) / 1000.0
        else:
            dt = 0.033
        fv = frame_features(fr, prev, dt)
        pose += fv[:64]          # pose channel: 64 dims/frame
        vel += fv[64:]           # velocity: 3 dims/frame
        traj += [(fr[0][0] - w0[0]) / scale0, (fr[0][1] - w0[1]) / scale0]
        prev = (fr[0][0], fr[0][1])
    # smooth velocity + trajectory (5-frame moving average) to suppress landmark jitter
    def smooth(seq, dim):
        out = []
        for k in range(T):
            lo, hi = max(0, k - 2), min(T, k + 3)
            seg = seq[lo * dim:hi * dim]
            out += [sum(seg[d::dim]) / len(seg[d::dim]) for d in range(dim)]
        return out
    motion = smooth(vel, 3) + smooth(traj, 2)
    dur = (timestamps[-1] - timestamps[0]) / 1000.0 if n > 1 else 0.0
    path = 0.0; speeds = []
    for i in range(1, n):
        d = math.hypot(frames[i][0][0] - frames[i - 1][0][0], frames[i][0][1] - frames[i - 1][0][1])
        path += d; speeds.append(d)
    dx = frames[-1][0][0] - frames[0][0][0]; dy = frames[-1][0][1] - frames[0][0][1]
    glob = [dur, path, dx, dy, (sum(speeds) / len(speeds) if speeds else 0.0),
            (max(speeds) if speeds else 0.0), math.hypot(dx, dy)]
    # motion energy: max wrist excursion from start (hand-size units). Extent, not
    # accumulated path length, so landmark jitter does not inflate it for still holds.
    traj_s = smooth(traj, 2)
    energy = max((math.hypot(traj_s[k * 2], traj_s[k * 2 + 1]) for k in range(T)), default=0.0)
    return (_unit(pose)[0], _unit(motion)[0], _unit(glob)[0], energy)

W_POSE, W_MOTION, W_GLOBAL = 0.50, 0.35, 0.15
STILL_PATH = 0.25  # hand-size units of wrist excursion below which a gesture counts as "still"

def _cos(x, y):
    nx = math.sqrt(sum(v * v for v in x)); ny = math.sqrt(sum(v * v for v in y))
    if nx < 1e-9 or ny < 1e-9:
        return 0.0
    return sum(p * q for p, q in zip(x, y))

def seq_similarity(a, b):
    """a, b: (pose, motion, global, energy) tuples. Weighted channel similarity with still-gating."""
    still_a, still_b = a[3] < STILL_PATH, b[3] < STILL_PATH
    if still_a and still_b:
        motion_sim = 1.0
    elif still_a or still_b:
        motion_sim = 0.0
    else:
        motion_sim = _cos(a[1], b[1])
    return W_POSE * _cos(a[0], b[0]) + W_MOTION * motion_sim + W_GLOBAL * _cos(a[2], b[2])

# ---------------------------------------------------------------- classifier (mirrors Kotlin)
class GestureClassifier:
    def __init__(self):
        self.templates = {}   # gesture_id -> [feature tuples]
        self.thresholds = {}  # gesture_id -> float
    def add_gesture(self, gid, threshold=0.85):
        self.templates[gid] = []; self.thresholds[gid] = threshold
    def train_sample(self, gid, vec):
        self.templates[gid].append(vec)
    def recognize(self, vec):
        best, best_score, second = None, -1.0, -1.0
        for gid, tpls in self.templates.items():
            s = max((seq_similarity(vec, t) for t in tpls), default=-1.0)
            if s > best_score:
                second = best_score; best_score = s; best = gid
            elif s > second:
                second = s
        if best is None:
            return None, 0.0, 0.0
        return best, best_score, best_score - second

# ---------------------------------------------------------------- experiment
GESTURES = {
    "Open Palm Hold":   lambda: gen_sequence(("hold", "open_palm")),
    "Fist Hold":        lambda: gen_sequence(("hold", "fist")),
    "Pinch Hold":       lambda: gen_sequence(("hold", "pinch")),
    "Point Hold":       lambda: gen_sequence(("hold", "point")),
    "Swipe Right":      lambda: gen_sequence(("swipe", "open_palm", 0.35, 0.0)),
    "Swipe Left":       lambda: gen_sequence(("swipe", "open_palm", -0.35, 0.0)),
    "Swipe Down":       lambda: gen_sequence(("swipe", "open_palm", 0.0, 0.35)),
    "Circle":           lambda: gen_sequence(("circle", "point")),
    "Open-Close Wave":  lambda: gen_sequence(("open_close",)),
    "Thumbs Up":        lambda: gen_sequence(("hold", "thumbs_up")),
    "Peace Hold":       lambda: gen_sequence(("hold", "peace")),
}

def main():
    print("Generating samples (4 train + 4 test per gesture, 11 gestures)...")
    train, test = {}, {}
    for name, gen in GESTURES.items():
        train[name] = [extract_sequence(gen()) for _ in range(4)]
        test[name] = [extract_sequence(gen()) for _ in range(4)]

    clf = GestureClassifier()
    for name in GESTURES:
        clf.add_gesture(name)
        for v in train[name]:
            clf.train_sample(name, v)

    # held-out test
    t0 = time.perf_counter()
    correct = total = 0; fps = []
    for name, vecs in test.items():
        for v in vecs:
            pred, score, margin = clf.recognize(v)
            ok = (pred == name and score >= clf.thresholds[name])
            correct += 1 if ok else 0; total += 1
            fps.append((name, pred, round(score, 3), round(margin, 3), ok))
    elapsed = (time.perf_counter() - t0) / total * 1000
    print(f"\nHeld-out accuracy: {correct}/{total} = {correct/total:.1%}   ({elapsed:.2f} ms/sequence)")
    for row in fps:
        if not row[4]:
            print("  MISS:", row)

    # leave-one-out cross-validation (honest estimate)
    loo_ok = loo_tot = 0
    for name, vecs in train.items():
        for held in range(len(vecs)):
            loo = GestureClassifier()
            for g2 in GESTURES:
                loo.add_gesture(g2)
                for i, v in enumerate(train[g2]):
                    if g2 == name and i == held:
                        continue
                    loo.train_sample(g2, v)
            pred, score, _ = loo.recognize(vecs[held])
            loo_ok += 1 if (pred == name and score >= loo.thresholds[name]) else 0
            loo_tot += 1
    print(f"Leave-one-out CV accuracy: {loo_ok}/{loo_tot} = {loo_ok/loo_tot:.1%}")

    # confusion check: worst cross-gesture similarities
    print("\nWorst cross-gesture template similarities (should stay below threshold):")
    worst = []
    names = list(GESTURES)
    for i, a in enumerate(names):
        for b in names[i + 1:]:
            s = max(seq_similarity(x, y) for x in train[a] for y in train[b])
            worst.append((round(s, 3), a, b))
    for s, a, b in sorted(worst, reverse=True)[:6]:
        print(f"  {s:.3f}  {a}  vs  {b}")

    # self-similarity floor (same gesture, different sample)
    print("\nSame-gesture cross-sample similarities (should stay above threshold):")
    for name in names:
        s = min(seq_similarity(train[name][i], train[name][j]) for i in range(4) for j in range(4) if i != j)
        print(f"  {s:.3f}  {name}")

if __name__ == "__main__":
    main()
