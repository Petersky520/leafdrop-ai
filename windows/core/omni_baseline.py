"""Oriented substrate fitting in the tangent/normal coordinates of the leaf."""
from math import atan, atan2, ceil, cos, degrees, hypot, radians, sin

import numpy as np
import cv2

TOUCHES_BOUNDARY = "液滴轮廓触及图像或 ROI 边界，请保留完整液滴。"


def frame_band_exclusions(mask):
    keep = mask.copy()
    for edges, dest in ((mask, keep), (mask[::-1], keep[::-1]),
                        (mask.T, keep.T), (mask.T[::-1], keep.T[::-1])):
        depth = len(edges)
        limit = min(depth // 5, max(9, min(18, depth // 40)))
        if limit < 5 or edges[0].mean() < .92:
            continue
        frac = edges[:limit + 2].mean(axis=1)
        for i in range(2, limit):
            if max(frac[i], frac[i + 2]) <= .70:
                dest[:i, ~edges[i + 2]] = False
                break
    return keep


def trim_needle(mask):
    """Remove only a long narrow stem with parallel sides entering from the frame.

    A clipped round cap widens immediately. Require a constant narrow section
    before a much wider shoulder, and leave ordinary substrate edges intact.
    """
    for side in (mask, mask[::-1], mask.T, mask.T[::-1]):
        width = side.shape[1]
        hits = np.flatnonzero(side[0])
        limit = max(5, min(18, width//35))
        if not 1 <= len(hits) <= limit or np.ptp(hits) >= limit:
            continue
        n = max(10, len(side)//30)
        counts = side.sum(axis=1)
        if np.max(abs(counts[:n]-len(hits))) > 2:
            continue
        center = int(hits.mean())
        if not side[:n, center].all():
            continue
        wide = np.flatnonzero(counts > limit)
        if not len(wide) or wide[0] >= .65*len(side):
            continue
        end = wide[0]
        if np.all(side[:end, center]) and counts[end:end+5].max() > 2*limit:
            side[:end] = False
    return mask


def main_support(mask):
    """Largest 8-connected component supported by at least four frame pixels."""
    count, labels, stats, _ = cv2.connectedComponentsWithStats(mask.astype(np.uint8))
    border = np.concatenate((labels[0], labels[-1], labels[1:-1, 0], labels[1:-1, -1]))
    area = stats[:, cv2.CC_STAT_AREA].copy()
    area[np.bincount(border, minlength=count) < 4] = 0
    area[0] = 0
    index = area.argmax()
    return labels == index if area[index] > max(30, mask.size // 125) else None


def surface_edges(gray, threshold, support):
    parts = []
    for g, m, flip in ((gray, support, False), (gray.T, support.T, True)):
        y, x = np.nonzero(m[:, 1:] != m[:, :-1])
        a, b = g[y, x].astype(float), g[y, x + 1].astype(float)
        valid = (a <= threshold) != (b <= threshold)
        xx = x[valid] + (threshold + .5 - a[valid]) / (b[valid] - a[valid])
        parts.append(np.column_stack((y[valid], xx) if flip else (xx, y[valid])))
    return np.vstack(parts)


def line_candidates(edges, w, h):
    sample = edges[::max(1, len(edges) // 900)]
    x, y = sample.T
    diag, span = ceil(hypot(w, h)), max(12, .14 * min(w, h))
    seeds = []
    for angle in range(-90, 90):
        tx, ty = cos(radians(angle)), sin(radians(angle))
        bins = np.bincount(np.rint(tx*y - ty*x).astype(int) + diag)
        votes = np.convolve(bins, [1, 1, 1], mode="full")
        peak = votes.argmax()
        if votes[peak] >= 6:
            seeds.append((tx, ty, peak - diag - 1))
    a, b = sample[np.random.default_rng(43).integers(len(sample), size=(2, 1500))]
    dx, dy = (b - a).T
    length = np.hypot(dx, dy)
    ok = length > span
    tx = abs(dx[ok]) / length[ok]
    ty = np.where(dx[ok] < 0, -dy[ok], dy[ok]) / length[ok]
    all_lines = np.vstack((np.asarray(seeds).reshape(-1, 3),
                           np.column_stack((tx, ty, tx*a[ok, 1] - ty*a[ok, 0]))))
    best = {}
    for i in range(0, len(all_lines), 96):
        group = all_lines[i:i+96]
        tx, ty, d = group.T[:, :, None]
        residual = abs(tx*y - ty*x - d)
        hit = residual <= 2.8
        count = hit.sum(axis=1)
        along = tx*x + ty*y
        width = (np.max(along, axis=1, where=hit, initial=-np.inf)
                 - np.min(along, axis=1, where=hit, initial=np.inf))
        score = count - .18 * (hit * residual).sum(axis=1) + .06 * width
        for j in np.flatnonzero((count >= 9) & (width >= span)):
            u, v, distance = group[j]
            key = round(degrees(atan2(v, u))/2), round((distance + v*(w-1)/2 - u*(h-1)/2)/4)
            if key not in best or score[j] > best[key][0]:
                best[key] = score[j], group[j]
    return [v for _, v in sorted(best.values(), key=lambda p: -p[0])[:36]]


def local(line, points):
    tx, ty, d = line
    x, y = points.T
    return tx*x + ty*y, tx*y - ty*x - d


def pivot_line(line, x, y, angle):
    tx, ty, d = line
    c, s = cos(angle), sin(angle)
    return np.array([tx*c - ty*s, tx*s + ty*c, (d+y)*c - x*s])


def robust_line(seed, points):
    if len(points) < 8:
        return None
    line = seed
    x, y = local(seed, points)
    for _ in range(4):
        error = abs(local(line, points)[1])
        tol = np.clip(3.4 * np.median(error), 1.25, 2.8)
        weight = (error <= tol) / (1 + (error/tol)**2)
        total = weight.sum()
        if total < 5:
            return None
        mx, my = (weight*x).sum()/total, (weight*y).sum()/total
        var = (weight*(x-mx)**2).sum()
        if var < 1e-9:
            return None
        line = pivot_line(seed, mx, my, atan((weight*(x-mx)*(y-my)).sum()/var))
    return line


def touches_frame(line, border, shape):
    return np.any(local(line, border)[1] < -np.clip(.0065*min(shape), 3.2, 5.2))


def assess_surface(line, edges, mask, border):
    h, w = mask.shape
    tx, ty, d = line
    along, normal = local(line, edges)
    inside = abs(normal) <= 2.8
    if inside.sum() < 12:
        return None
    rise = np.clip(.01 * min(w, h), 4, 8)
    corners = [0, tx*(w-1), ty*(h-1), tx*(w-1)+ty*(h-1)]
    t = np.arange(np.floor(min(corners)), ceil(max(corners))+1)
    x, y = tx*t - ty*d, ty*t + tx*d
    valid = (x >= 0) & (x <= w-1) & (y >= 0) & (y <= h-1)
    n = valid.sum()
    if n < 12:
        return None

    def dark(offset):
        ix = np.rint(x - ty*offset).astype(int)
        iy = np.rint(y + tx*offset).astype(int)
        ok = valid & (ix >= 0) & (ix < w) & (iy >= 0) & (iy < h)
        ok[ok] = mask[iy[ok], ix[ok]]
        return ok

    below = dark(2*rise).sum()
    if below < .67*n:
        return None
    raised = np.flatnonzero(dark(-rise) | dark(-1.6*rise))
    touches = touches_frame(line, border, mask.shape)
    if not len(raised) or (not touches and len(raised) > .94*n):
        return None
    group = max(np.split(raised, np.flatnonzero(np.diff(raised) > 3)+1), key=np.ptp)
    left, right = t[group[0]], t[group[-1]]
    span = right - left + 1
    if span < 6 or len(raised)-span > max(8, .4*span):
        return None
    apex = np.max(-normal, where=(along >= left) & (along <= right), initial=0)
    if not 1.15*rise < apex <= 2.9*span:
        return None
    l, r = inside & (along < left-1), inside & (along > right+1)
    both = l | r
    total, short = both.sum(), min(l.sum(), r.sum())
    if (not touches and short < 5) or total < max(12, .12*n):
        return None
    width = np.ptp(along[both])
    if width < (.16 if touches else .43)*n:
        return None
    purity = (below - max(0, len(raised)-span))/n
    score = (width + .45*total + .25*short)*purity/(1 + .35*abs(normal[both]).mean())
    return score, line, left, right, short, touches


def refine_contact_knees(line, edges, coarse, left, right, guard):
    center = ceil(np.clip(.22*(right-left), 13, 52))
    outside_count = max(0, center - max(2, int(guard)))
    if not outside_count:
        return line
    along = local(coarse, edges)[0]
    offsets = local(line, edges)[1]
    knees = []
    for rough, sign in ((left, 1), (right, -1)):
        bins = np.full(2*center+1, np.inf)
        idx = center + np.rint((along-rough)*sign).astype(int)
        valid = (idx >= 0) & (idx < len(bins))
        np.minimum.at(bins, idx[valid], offsets[valid])
        outer = bins[:outside_count]
        outer = outer[abs(outer) <= 2.8]
        if len(outer) < 6:
            return line
        wing = np.median(outer)
        found = np.flatnonzero((abs(bins[:-6]-wing) <= 2) & (bins[4:-2] < wing-2.8)
                               & (bins[6:] <= bins[4:-2]+.5))
        if not len(found):
            return line
        tx, ty, d = coarse
        t = rough + sign*(found[0]+2-center)
        knees.append((local(line, np.array([tx*t-ty*d, ty*t+tx*d]))[0], wing))
    (x, a), (y, b) = knees
    if max(abs(a), abs(b)) < .35 or y-x < 8:
        return line
    angle = np.clip(.65*atan((b-a)/(y-x)), -radians(1.2), radians(1.2))
    return pivot_line(line, (x+y)/2, np.clip(.325*(a+b), -2.5, 2.5), angle)


def level_image(image_bgr, gray, line, anchor, offset, tilt_offset):
    """Combine the quarter turn and fine roll in one bilinear transform."""
    u, v, d = line
    orientation = degrees(atan2(v, u))
    quadrant = round(orientation / 90)
    angle = orientation + tilt_offset
    tilt = angle - quadrant * 90
    h, w = gray.shape
    pivot = np.array([u*anchor-v*d, v*anchor+u*d])
    # Offsets are vertical in the nearest upright quarter turn.
    q = radians(90 * quadrant)
    pivot += offset * np.array([-sin(q), cos(q)])
    size = (h, w) if quadrant % 2 else (w, h)
    center = (np.array([w, h]) - 1) / 2
    dest = (np.array(size) - 1) / 2 + np.array([[cos(q), sin(q)], [-sin(q), cos(q)]]) @ (pivot-center)
    if not 3 <= dest[1] < size[1] or not -90 < tilt < 90:
        raise ValueError("基线位置或倾角超出图像可测范围。")
    matrix = cv2.getRotationMatrix2D(tuple(pivot), angle, 1)
    matrix[:, 2] += dest - pivot
    if abs(tilt) > 15:
        corners = np.array([[0, 0, 1], [0, h-1, 1], [w-1, 0, 1], [w-1, h-1, 1]]) @ matrix.T
        low = np.floor(corners.min(axis=0)) - 2
        size = tuple((np.ceil(corners.max(axis=0)) - low + 3).astype(int))
        dest -= low
        matrix[:, 2] -= low
    if image_bgr.ndim == 2:
        image_bgr = cv2.cvtColor(image_bgr, cv2.COLOR_GRAY2BGR)
    bg = image_bgr[np.unravel_index(gray.argmax(), gray.shape)].tolist()
    rotated = cv2.warpAffine(image_bgr, matrix, size, flags=cv2.INTER_LINEAR, borderValue=bg)
    levels = cv2.warpAffine(gray, matrix, size, flags=cv2.INTER_LINEAR, borderValue=int(gray.max()))
    # Project the actual leaf surface separately from the user-adjusted baseline.
    x = dest[0] - offset*sin(radians(tilt))
    surface = dest[1] - offset*cos(radians(tilt)) - np.tan(radians(tilt_offset))*(np.arange(size[0])-x)
    return dict(rotated_bgr=rotated, gray=levels, baseline_y_px=float(dest[1]), surface=surface,
                baseline_tilt_deg=tilt, orientation_correction_deg=angle)


def find_omni_baseline(image_bgr, gray, threshold, baseline_y_offset_px=0.0, baseline_tilt_offset_deg=0.0):
    """Return a leveled measurement frame or None if no supported leaf edge exists."""
    mask = main_support(trim_needle(frame_band_exclusions(gray <= threshold)))
    if mask is None:
        return None
    edges = surface_edges(gray, threshold, mask)
    if len(edges) < 16:
        return None
    frame = mask.copy()
    frame[1:-1, 1:-1] = False
    border = np.column_stack(np.nonzero(frame)[::-1])
    best = None
    for seed in line_candidates(edges, *gray.shape[::-1]):
        line = robust_line(seed, edges[abs(local(seed, edges)[1]) <= 2.8])
        if line is None:
            continue
        for oriented in (line, -line):
            candidate = assess_surface(oriented, edges, mask, border)
            if candidate and (best is None or candidate[0] > best[0]):
                best = candidate
    if not best:
        return None
    _, coarse, left, right, short, touches = best
    guard = max(3, .04*(right-left))
    x, y = local(coarse, edges)
    wings = edges[(abs(y) <= 3.2) & ((x < left-guard) | (x > right+guard))]
    line = robust_line(coarse, wings)
    if line is None:
        line = coarse
    fine = refine_contact_knees(line, edges, coarse, left, right, guard)
    if touches or touches_frame(fine, border, gray.shape):
        raise ValueError(TOUCHES_BOUNDARY)
    err = np.median(abs(local(fine, wings)[1])) if len(wings) else 3.2
    confidence = "HIGH" if short >= 12 and err <= .7 else "MEDIUM" if short >= 5 and err <= 1.8 else "LOW"
    note = "全向基线 · 双翼亚像素精修" if fine is line else "全向基线 · 双翼与接触拐点精修"
    clean = np.where((gray <= threshold) & ~mask, gray.max(), gray)
    center = (left+right)/2
    anchor = local(fine, np.array([coarse[0]*center-coarse[1]*coarse[2],
                                   coarse[1]*center+coarse[0]*coarse[2]]))[0]
    result = level_image(image_bgr, clean, fine, anchor, baseline_y_offset_px, baseline_tilt_offset_deg)
    return dict(result, baseline_confidence=confidence, baseline_method_note=note)
