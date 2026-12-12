"""从液滴剪影测量接触角，并分析叶面润湿随时间的变化。"""

from math import acos, atan, atan2, cos, degrees, pi, radians, sin, sqrt
from numbers import Integral
from pathlib import Path
import os
import warnings

import cv2
import numpy as np
import pandas as pd
from PIL import Image, ImageDraw, ImageFont, ImageOps
from scipy.optimize import OptimizeWarning, curve_fit, least_squares

from .omni_baseline import TOUCHES_BOUNDARY, find_omni_baseline


TOP_DOWN_GRADE = "顶视铺展参考"
FIT_METHODS = ("ellipse", "circle", "height_width", "polynomial")
POLARITIES = ("backlight_dark_drop", "bright_drop")
WETTING_GRADES = (
    "超亲水 (<10°)", "易润湿铺展 (10°–60°)", "中等润湿 (60°–90°)",
    "疏水易滚落 (90°–150°)", "超疏水不润湿 (>=150°)",
)
_CLOSE_KERNEL = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (3, 3))
_ALPHA = 0.5  # uint8 Otsu 将阈值本身归到暗侧，分界位于相邻灰阶之间。


def _finite(value, label):
    try:
        number = float(value)
    except (TypeError, ValueError, OverflowError) as error:
        raise ValueError(f"{label}必须为有限数值。") from error
    if not np.isfinite(number):
        raise ValueError(f"{label}必须为有限数值。")
    return number


def classify_wetting_grade(angle_deg: float) -> str:
    """按接触角阈值返回五级叶面润湿分类。"""
    angle = _finite(angle_deg, "接触角")
    return WETTING_GRADES[np.searchsorted((10, 60, 90, 150), angle, side="right")]


def read_image_bgr(path: str | Path) -> np.ndarray:
    """以 BGR 格式解码图片，支持中文和空格路径。"""
    path = Path(path)
    try:
        if not path.stat().st_size:
            raise ValueError(f"图像文件为空：{path}")
        with Image.open(path) as src, ImageOps.exif_transpose(src) as upright, upright.convert("RGB") as rgb:
            return cv2.cvtColor(np.asarray(rgb), cv2.COLOR_RGB2BGR)
    except FileNotFoundError as error:
        raise ValueError(f"图像文件不存在：{path}") from error
    except (OSError, cv2.error) as error:
        raise ValueError(f"无法读取或解码图像：{path}") from error


def write_image_png(path: str | Path, image_bgr: np.ndarray) -> Path:
    """将图像编码为 PNG，再将字节写入目标路径。"""
    path = Path(path)
    try:
        if not isinstance(image_bgr, np.ndarray) or not image_bgr.size:
            raise ValueError("待保存的图像为空。")
        ok, data = cv2.imencode(".png", image_bgr)
        if not ok:
            raise ValueError(f"无法编码 PNG 图像：{path}")
        path.write_bytes(data.tobytes())
    except (OSError, cv2.error) as error:
        raise ValueError(f"无法保存 PNG 图像：{path}") from error
    return path


def _as_bgr(image):
    if not isinstance(image, np.ndarray) or not image.size or image.ndim not in (2, 3):
        raise ValueError("请输入非空的灰度、BGR 或 BGRA 图像。")
    if image.ndim == 3 and image.shape[2] not in (3, 4):
        raise ValueError("彩色图像须包含 BGR 或 BGRA 通道。")
    if image.dtype != np.uint8:
        if image.dtype.kind not in "uif" or not np.isfinite(image).all():
            raise ValueError("图像像素必须为有限数值。")
        peak = image.max()
        if image.dtype.kind == "f" and peak <= 1 and image.min() >= 0:
            image = image * 255
        elif image.dtype == np.uint16 and peak > 255:
            image = image.astype(np.float32) * (255 / peak)
        image = np.rint(image).clip(0, 255).astype(np.uint8)
    if image.ndim == 2:
        return cv2.cvtColor(image, cv2.COLOR_GRAY2BGR)
    if image.shape[2] == 4:
        return cv2.cvtColor(image, cv2.COLOR_BGRA2BGR)
    return image


def _crop(image, roi):
    if roi is None:
        return image, (0, 0)
    try:
        values = tuple(roi)
    except TypeError as error:
        raise ValueError("ROI 须为 (x, y, 宽度, 高度) 四个整数。") from error
    if len(values) != 4 or any(not isinstance(x, Integral) or isinstance(x, bool) for x in values):
        raise ValueError("ROI 须为 (x, y, 宽度, 高度) 四个整数。")
    x, y, width, height = map(int, values)
    if min(x, y) < 0 or min(width, height) <= 0 or x + width > image.shape[1] or y + height > image.shape[0]:
        raise ValueError("ROI 尺寸须为正数且整个区域须位于图像边界内。")
    return image[y:y + height, x:x + width], (x, y)


def _manual_line(points, origin):
    try:
        coordinates = np.asarray(points, dtype=float)
    except (TypeError, ValueError, OverflowError) as error:
        raise ValueError("手动基线须由两个有限坐标点 ((x1, y1), (x2, y2)) 定义。") from error
    if (coordinates.shape != (2, 2) or not np.isfinite(coordinates).all()
            or coordinates[0, 0] == coordinates[1, 0]):
        raise ValueError("手动基线须由两个横坐标不同的有限坐标点定义。")
    local = coordinates - origin
    slope = (local[1, 1] - local[0, 1]) / (local[1, 0] - local[0, 0])
    return slope, local.mean(axis=0)


def _dark_mask(gray, threshold):
    foreground = (gray <= threshold).astype(np.uint8)
    return cv2.morphologyEx(foreground, cv2.MORPH_CLOSE, _CLOSE_KERNEL)


def _surface_crossings(gray, threshold):
    mask = _dark_mask(gray, threshold)
    # 连续三个暗像素能排除背景中孤立噪点，插值仍使用原始灰度。
    runs = mask[:-2] & mask[1:-1] & mask[2:]
    x = np.flatnonzero(runs.any(axis=0))
    first = runs[:, x].argmax(axis=0)
    x, first = x[first > 0], first[first > 0]
    candidates = np.clip(first[None, :] + np.arange(-2, 3)[:, None], 1, gray.shape[0] - 1)
    above = gray[candidates - 1, x].astype(float)
    below = gray[candidates, x].astype(float)
    crossing = (above > threshold) & (below <= threshold)
    scores = np.where(crossing, below - above + 256 - np.abs(candidates - first), 0)
    best = scores.argmax(axis=0)
    ix = np.flatnonzero(crossing.any(axis=0))
    rows = best[ix]
    a, b = above[rows, ix], below[rows, ix]
    y = candidates[rows, ix] - 1 + (a - threshold - _ALPHA) / (a - b)
    return x[ix], y


def _fit_surface(gray, threshold):
    width = gray.shape[1]
    x, y = _surface_crossings(gray, threshold)
    left = np.flatnonzero(x < .38 * width)
    right = np.flatnonzero(x >= .62 * width)
    if len(left) < 4 or len(right) < 4:
        raise ValueError("叶面基线的两侧缺少可见的明暗交界，请调整 ROI 或指定手动基线。")

    # 以两侧参考带提出候选线，再用整幅图中的低残差列复核。
    left = left[np.linspace(0, len(left) - 1, min(len(left), 18), dtype=int)]
    right = right[np.linspace(0, len(right) - 1, min(len(right), 18), dtype=int)]
    i, j = np.meshgrid(left, right)
    i, j = i.ravel(), j.ravel()
    slopes = (y[j] - y[i]) / (x[j] - x[i])
    intercepts = y[i] - slopes * x[i]
    residuals = np.abs(y - (slopes[:, None] * x + intercepts[:, None]))
    near = residuals <= 1.25
    scores = near.sum(axis=1) - np.minimum(residuals, 1.25).mean(axis=1)
    inliers = near[scores.argmax()]
    if inliers.sum() < max(8, .16 * width) or np.ptp(x[inliers]) < .48 * width:
        raise ValueError("无法从剪影中确定稳定的叶面基线，请调整 ROI 或指定手动基线。")
    for _ in range(3):
        slope, intercept = np.polyfit(x[inliers], y[inliers], 1)
        inliers = np.abs(y - (slope * x + intercept)) <= 1.25
    middle = (width - 1) / 2
    return float(slope), np.array((middle, slope * middle + intercept))


def _surface_after_rotation(line, matrix, width):
    slope, center = line
    direction = matrix[:, :2] @ np.array([1, slope])
    if abs(direction[0]) < 1e-8:
        return None
    x, y = matrix[:, :2] @ center + matrix[:, 2]
    return y + (np.array([0, width - 1]) - x) * direction[1] / direction[0]


def _subpixel_edges(points, gray, threshold):
    x, y = points.T
    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0)[y, x]
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1)[y, x]
    length = np.hypot(gx, gy)
    valid = length > 8
    if not valid.any():
        return np.empty((0, 2), dtype=np.float64)
    x, y = x[valid], y[valid]
    nx, ny = gx[valid] / length[valid], gy[valid] / length[valid]
    steps = np.arange(-2, 2.26, .25, dtype=np.float32)
    map_x = (x[:, None] + nx[:, None] * steps).astype(np.float32)
    map_y = (y[:, None] + ny[:, None] * steps).astype(np.float32)
    values = cv2.remap(gray.astype(np.float32), map_x, map_y, cv2.INTER_LINEAR,
                       borderMode=cv2.BORDER_REPLICATE)
    level = threshold + _ALPHA
    matches = (values[:, :-1] <= level) & (values[:, 1:] > level)
    hits = np.flatnonzero(matches.any(axis=1))
    segment = np.argmin(np.where(matches[hits], np.abs(steps[:-1] + .125), np.inf), axis=1)
    before, after = values[hits, segment], values[hits, segment + 1]
    offset = steps[segment] + .25 * (level - before) / (after - before)
    return np.column_stack((x[hits] + nx[hits] * offset, y[hits] + ny[hits] * offset))


def _droplet_contour(gray, threshold, baseline_y, substrate):
    height, width = gray.shape
    x = np.arange(width)
    upper_limit = np.full(width, baseline_y)
    if substrate is not None:
        if len(substrate) == 2:
            substrate = np.linspace(*substrate, width)
        upper_limit = np.minimum(upper_limit, substrate)
    mask = _dark_mask(gray, threshold)
    mask[np.arange(height)[:, None] > upper_limit - .75] = 0
    n_labels, labels, stats, _ = cv2.connectedComponentsWithStats(mask)
    if n_labels == 1:
        raise ValueError("基线上方未找到液滴轮廓。")
    largest = 1 + stats[1:, cv2.CC_STAT_AREA].argmax()
    if stats[largest, cv2.CC_STAT_AREA] < 20:
        raise ValueError("基线上方液滴面积过小，无法稳定拟合。")
    contours, _ = cv2.findContours((labels == largest).astype(np.uint8),
                                   cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
    points = max(contours, key=len)[:, 0, :]
    x, y = points.T
    if ((x == 0) | (x == width - 1) | (y == 0)).any():
        raise ValueError(TOUCHES_BOUNDARY)
    edges = _subpixel_edges(points[y <= upper_limit[x] - 1.7], gray, threshold)
    edges = edges[edges[:, 1] <= baseline_y - .3]
    if len(edges) < 10 or not np.isfinite(edges).all():
        raise ValueError("有效液滴边缘点不足，请检查基线位置与剪影对比度。")
    return edges


def _taubin_circle(points):
    origin = points.mean(axis=0)
    centered = points - origin
    z = np.einsum("ij,ij->i", centered, centered)
    z_mean = z.mean()
    scale = 2 * sqrt(z_mean)
    if scale <= 0:
        raise ValueError("液滴边缘退化，无法拟合圆。")
    _, _, vectors = np.linalg.svd(np.column_stack(((z - z_mean) / scale, centered)), full_matrices=False)
    a, bx, by = vectors[-1]
    if abs(a) < 1e-10:
        raise ValueError("液滴轮廓近似直线，无法确定圆的曲率。")
    middle = -scale * np.array([bx, by]) / (2 * a)
    return origin + middle, sqrt(middle @ middle + z_mean)


def _ellipse_geometry(points, circle_center, radius, baseline_y, circle_angle):
    xy = (points - circle_center) / radius
    shallow = np.clip((65 - circle_angle) / 35, 0, 1)
    shape_penalty = (.0005 + .025 * shallow**2) * sqrt(len(points))

    def residual(params):
        cx, cy, r, eccentricity, skew = params
        matrix = np.array([[1 + eccentricity, skew], [skew, 1 - eccentricity]])
        delta = xy - (cx, cy)
        normal = delta @ matrix
        sampson = ((delta * normal).sum(axis=1) - r*r) / np.maximum(2 * np.linalg.norm(normal, axis=1), 1e-8)
        return np.r_[sampson, shape_penalty * np.array([eccentricity, skew])]

    fit = least_squares(
        residual, [0, 0, 1, 0, 0],
        bounds=([-5, -5, .15, -.69, -.69], [5, 5, 5, .69, .69]), max_nfev=150,
    )
    if not fit.success:
        raise ValueError("椭圆切线拟合未收敛，请检查液滴轮廓与基线位置。")
    cx, cy, r, eccentricity, skew = fit.x
    a, c = 1 + eccentricity, 1 - eccentricity
    dy = (baseline_y - circle_center[1]) / radius - cy
    discriminant = (skew * dy)**2 - a * (c * dy**2 - r**2)
    if discriminant <= 0:
        raise ValueError("拟合椭圆与基线没有两个交点，请检查手动基线或偏移。")
    dx = (-skew * dy + np.array([-1, 1]) * sqrt(discriminant)) / a
    gx, gy = a * dx + skew * dy, skew * dx + c * dy
    angles = (degrees(atan2(-gx[0], -gy[0])), degrees(atan2(gx[1], -gy[1])))
    return circle_center[0] + radius * (cx + dx), angles


def _local_tangent(points, baseline_y, apex_x, height, left):
    on_side = points[:, 0] < apex_x if left else points[:, 0] >= apex_x
    xs, ys = points[on_side].T
    s = baseline_y - ys
    upper = min(.40 * height, 20.0)
    near = np.flatnonzero((s >= 1.5) & (s <= upper))
    if len(near) < 6:
        near = np.argsort(s)[:6]
    if len(near) < 3 or np.ptp(s[near]) < .8:
        raise ValueError("接触线附近的局部边缘点不足，无法拟合切线。")
    scale = max(s[near])
    coeffs = np.polynomial.polynomial.polyfit(s[near] / scale, xs[near], 2)
    slope = coeffs[1] / scale
    return degrees(atan2(1, slope if left else -slope))


def _circle_tuple(points):
    center, radius = _taubin_circle(points)
    return (*center, radius)


def correct_oblique_contact_angle(apparent_angle_deg, pitch_deg):
    if not 0 <= apparent_angle_deg <= 180 or not -32 <= pitch_deg <= 32:
        raise ValueError("表观接触角或俯角超出球冠校正范围。")
    return degrees(acos(np.clip(cos(radians(apparent_angle_deg))/cos(radians(pitch_deg)), -1, 1)))


def fit_projected_footprint(points, baseline, circle, pitch_deg):
    x, y, r0 = circle
    alpha = radians(abs(pitch_deg))
    c, ss = cos(alpha), sin(alpha)**2
    center = (y-baseline)/r0
    depth = center/c
    if not ss or r0*depth*ss/c < .2*(baseline-points[:, 1].min()):
        return degrees(acos(np.clip(center, -1, 1)))
    xs, ups = (points[:, 0]-x)/r0, (baseline-points[:, 1])/r0

    def residual(params):
        shift, radius, d = params
        u, v = (xs-shift)/radius, ups/radius
        b = v + d*c
        foot = (u*u+v*v/ss+d*d-1)/np.maximum(2*np.hypot(u, v/ss), 1e-8)
        arc = (u*u+b*b-1)/np.maximum(2*np.hypot(u, b), 1e-8)
        return radius*np.where(v < d*ss/c, foot, arc)

    params = least_squares(residual, [0, 1, np.clip(depth, 0, c)], bounds=([-.35, .4, 0], [.35, 2.5, c])).x
    return degrees(acos(params[2]*c))


def estimate_oblique_pitch(points, baseline, circle):
    x, y, radius = circle
    up = baseline-points[:, 1]
    height = up.max()
    if height < 35:
        return 0.
    # A shallow cap can leave only a short circular segment. Refine on
    # increasingly high arcs, but require symmetric evidence on both wings.
    for fraction in (.54, .80, .92):
        cap = up >= fraction*height
        if cap.sum() < 20:
            return 0.
        if fraction > .54:
            x, y, radius = _circle_tuple(points[cap])
        dx = points[:, 0]-x
        if abs(np.hypot(dx, points[:, 1]-y)-radius)[cap].mean() < .10:
            break
    else:
        return 0.
    center = (y-baseline)/radius
    if not .16 <= center <= .93:
        return 0.
    lower = (up >= 2) & (up <= min(.13*height, .15*radius))
    sides = [lower & (dx < 0), lower & (dx >= 0)]
    if min(side.sum() for side in sides) < 7:
        return 0.

    def errors(deg):
        c, s = cos(radians(deg)), sin(radians(deg))
        v = up/radius
        arc = 1-(v+center)**2
        if deg:
            arc = np.where(v < center*(s/c)**2, 1-(center/c)**2-(v/s)**2, arc)
        diff = abs(abs(dx)-radius*np.sqrt(np.maximum(0, arc)))
        return np.array([diff[side].mean() for side in sides])

    initial = errors(0)
    if initial.min() < .16:
        return 0.
    pitch = min(range(4, 33), key=lambda p: errors(p).sum())
    return float(pitch) if (errors(pitch) < np.minimum(.65, .4*initial)).all() else 0.


def find_top_down_droplet(gray, threshold):
    """Measure a closed, sufficiently filled footprint and reject clipped drops."""
    h, w = gray.shape
    count, labels, stats, _ = cv2.connectedComponentsWithStats(_dark_mask(gray, threshold))
    clipped = largest = 0
    for index in range(1, count):
        x, y, a, b, area = map(int, stats[index])
        if area < max(20, .35*a*b) or min(a, b) < 5 or max(a, b) > 5*min(a, b):
            continue
        if x == 0 or y == 0 or x+a == w or y+b == h:
            if a < w and b < h:
                clipped = max(clipped, area)
        elif area > largest:
            mask = (labels[y:y+b, x:x+a] == index).astype(np.uint8)
            moments = cv2.moments(mask, binaryImage=True)
            xx, yy, xy = (moments[k]/area for k in ("mu20", "mu02", "mu11"))
            minor = 4*sqrt(max(0, (xx+yy-np.hypot(xx-yy, 2*xy))/2))
            if minor >= 3:
                largest, selected, short = area, index, minor
    if clipped and clipped >= .35*largest:
        raise ValueError(TOUCHES_BOUNDARY)
    if not largest:
        raise ValueError("缺少可信的侧视基线或完整铺展轮廓。")
    contours, _ = cv2.findContours((labels == selected).astype(np.uint8), cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
    points = max(contours, key=len)[:, 0, :]
    edges = _subpixel_edges(points, gray, threshold)
    return edges if len(edges) >= 5 else points.astype(float), 2*sqrt(largest/np.pi), float(short)


def _top_down(original, image, points, width, height, pitch, method, polarity, correction=0.0):
    left, right = (tuple(points[i]) for i in (points[:, 0].argmin(), points[:, 0].argmax()))
    return dict(
        theta_left=0.0, theta_right=0.0, theta_avg=0.0, theta_asymmetry=0.0, theta_circle=0.0,
        theta_ellipse_left=0.0, theta_ellipse_right=0.0, theta_ellipse_avg=0.0, theta_height_width=0.0,
        theta_poly_left=0.0, theta_poly_right=0.0, theta_poly_avg=0.0, method=method, polarity=polarity,
        baseline_tilt_deg=0.0, baseline_y_px=float((left[1]+right[1])/2), left_contact_px=left,
        right_contact_px=right, drop_height_px=height, base_width_px=width, aspect_ratio=height/width,
        spreading_factor=1.0, wetting_grade=TOP_DOWN_GRADE, rotated_bgr=image.copy(), contour_points=points,
        left_tangent=(0.0, 0.0), right_tangent=(0.0, 0.0), original_bgr=original.copy(),
        warnings=["顶视或大俯角图像仅供铺展尺寸参考，无法测量真实接触角，禁止写回配方表。"],
        orientation_correction_deg=correction, baseline_confidence="LOW",
        baseline_method_note="大俯角 · 可见液滴投影" if abs(pitch) > 32 else "闭合液滴铺展轮廓",
        estimated_pitch_deg=pitch, perspective_mode="TOP_DOWN_FALLBACK", apparent_theta_avg=None,
        can_append_angle=False,
    )


def measure_contact_angle(
    image_bgr=None, *, roi=None, polarity="backlight_dark_drop", manual_baseline=None,
    baseline_y_offset_px=0.0, baseline_tilt_offset_deg=0.0, method="ellipse",
    camera_pitch_deg=None, allow_top_down_fallback=True, image_or_path=None,
) -> dict:
    """测量四种接触角。ROI 和手动基线使用原图坐标，结果坐标使用校正图。"""
    if image_or_path is not None:  # Legacy keyword used before the BGR interface.
        if image_bgr is not None:
            raise ValueError("请只指定一个图像输入。")
        image_bgr = image_or_path
    if polarity not in POLARITIES:
        raise ValueError("未知图像极性，请选择背光暗液滴或亮液滴。")
    if method not in FIT_METHODS:
        raise ValueError("未知接触角拟合方法。")
    original = (read_image_bgr(image_bgr) if isinstance(image_bgr, (str, Path))
                else _as_bgr(image_bgr))
    bgr, origin = _crop(original, roi)
    height, width = bgr.shape[:2]
    if min(height, width) < 8:
        raise ValueError("图像或 ROI 尺寸过小，无法分辨液滴与叶面。")
    y_offset = _finite(baseline_y_offset_px, "基线垂直偏移")
    tilt_offset = _finite(baseline_tilt_offset_deg, "基线倾角偏移")
    manual = _manual_line(manual_baseline, origin) if manual_baseline is not None else None

    gray = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
    if polarity == "bright_drop":
        gray = 255 - gray
    blurred = cv2.GaussianBlur(gray, (5, 5), .9)
    threshold, _ = cv2.threshold(blurred, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    dark, light = blurred[blurred <= threshold], blurred[blurred > threshold]
    if min(dark.size, light.size) < 20 or light.mean() - dark.mean() < 9:
        raise ValueError("图像对比度不足，无法分辨液滴和叶面剪影。")
    pitch = 0.0 if camera_pitch_deg is None else _finite(camera_pitch_deg, "相机俯角")
    if isinstance(camera_pitch_deg, (bool, np.bool_)) or abs(pitch) > 90:
        raise ValueError("相机俯角须在 −90° 至 90° 之间。")
    if abs(pitch) > 32 and not allow_top_down_fallback:
        raise ValueError("相机俯角超过 32°，无法测角。")
    if manual is not None:
        try:
            substrate = _fit_surface(blurred, threshold)
        except ValueError:
            substrate = None

        slope, center = manual
        tilt = degrees(atan(slope)) + tilt_offset
        center = center + (0, y_offset)
        baseline_y = float(center[1])
        if not 3 <= baseline_y < height or not -90 < tilt < 90:
            raise ValueError("基线位置或倾角超出图像可测范围。")
        matrix = cv2.getRotationMatrix2D(tuple(center), tilt, 1.0)
        rotated, rotated_gray = [
            cv2.warpAffine(source, matrix, (width, height), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)
            for source in (bgr, blurred)
        ]
        surface = _surface_after_rotation(substrate, matrix, width) if substrate is not None else None
        correction, confidence, note = tilt, "HIGH", "手动指定基线"
    else:
        level = find_omni_baseline(bgr, blurred, threshold, y_offset, tilt_offset)
        if level is None:
            if not allow_top_down_fallback:
                raise ValueError("缺少可信的侧视基线。")
            return _top_down(original, bgr, *find_top_down_droplet(blurred, threshold), pitch, method, polarity)
        rotated, rotated_gray = level["rotated_bgr"], level["gray"]
        baseline_y, surface = level["baseline_y_px"], level["surface"]
        tilt, correction = level["baseline_tilt_deg"], level["orientation_correction_deg"]
        confidence, note = level["baseline_confidence"], level["baseline_method_note"]
    edges = _droplet_contour(rotated_gray, threshold, baseline_y, surface)
    y_min = edges[:, 1].min()
    drop_height = float(baseline_y - y_min)
    if drop_height < 4:
        raise ValueError("液滴高度不足 4 像素，无法稳定测角。")

    if abs(pitch) > 32:
        area = cv2.contourArea(edges.astype(np.float32))
        return _top_down(original, rotated, edges, 2*sqrt(max(area, 1)/np.pi), drop_height,
                         pitch, method, polarity, correction)
    circle_center, radius = _taubin_circle(edges)
    circle_angle = degrees(np.arccos(np.clip((circle_center[1] - baseline_y) / radius, -1, 1)))
    (x_left, x_right), ellipse = _ellipse_geometry(edges, circle_center, radius, baseline_y, circle_angle)
    base_width = float(x_right - x_left)
    if base_width < 6:
        raise ValueError("液滴接触线宽度不足 6 像素，无法稳定测角。")
    height_width_angle = 2 * degrees(atan(2 * drop_height / base_width))
    apex_x = edges[edges[:, 1] <= y_min + .7, 0].mean()
    poly = tuple(_local_tangent(edges, baseline_y, apex_x, drop_height, left) for left in (True, False))
    theta_left, theta_right = {
        "ellipse": ellipse, "circle": (circle_angle, circle_angle),
        "height_width": (height_width_angle, height_width_angle), "polynomial": poly,
    }[method]

    volume = np.pi * drop_height / 6 * (3 * (base_width / 2)**2 + drop_height**2)
    notices = []
    if abs(np.mean(ellipse) - np.mean(poly)) > 6:
        notices.append("全局椭圆与局部切线测角相差超过 6°，请复核接触线和液滴轮廓。")

    if camera_pitch_deg is None and manual is None and not (y_offset or tilt_offset):
        cap = edges[edges[:, 1] <= baseline_y - .54*drop_height]
        if len(cap) >= 20:
            try:
                pitch = estimate_oblique_pitch(edges, baseline_y, _circle_tuple(cap))
            except ValueError:
                pitch = 0.0  # No stable circular arc on which to infer pitch.
    mode, apparent = "SIDE_VIEW", None
    if abs(pitch) >= 4:
        upper = edges[edges[:, 1] <= baseline_y - .24*drop_height]
        circle = _circle_tuple(upper) if len(upper) >= 20 else (*circle_center, radius)
        apparent = fit_projected_footprint(edges, baseline_y, circle, pitch)
        theta_left = theta_right = correct_oblique_contact_angle(apparent, pitch)
        mode = "OBLIQUE_CORRECTED"
        notices.append(f"已按俯角 {pitch:.1f}° 执行球冠透视校正（表观 {apparent:.2f}° → 校正 {theta_left:.2f}°）。")
        if theta_left <= abs(pitch)+1:
            notices.append("液滴可见圆弧过短，校正角仅作参考。请降低相机俯角后复测。")
    theta_avg = (theta_left + theta_right) / 2
    return {
        "orientation_correction_deg": correction, "baseline_confidence": confidence,
        "baseline_method_note": note, "estimated_pitch_deg": pitch, "perspective_mode": mode,
        "apparent_theta_avg": apparent, "can_append_angle": True,
        "theta_left": theta_left, "theta_right": theta_right, "theta_avg": theta_avg,
        "theta_asymmetry": abs(theta_left - theta_right), "theta_circle": circle_angle,
        "theta_ellipse_left": ellipse[0], "theta_ellipse_right": ellipse[1],
        "theta_ellipse_avg": sum(ellipse) / 2, "theta_height_width": height_width_angle,
        "theta_poly_left": poly[0], "theta_poly_right": poly[1], "theta_poly_avg": sum(poly) / 2,
        "method": method, "polarity": polarity, "baseline_tilt_deg": tilt, "baseline_y_px": baseline_y,
        "left_contact_px": (float(x_left), baseline_y), "right_contact_px": (float(x_right), baseline_y),
        "drop_height_px": drop_height, "base_width_px": base_width, "aspect_ratio": drop_height / base_width,
        "spreading_factor": base_width / (6 * volume / np.pi)**(1 / 3),
        "wetting_grade": classify_wetting_grade(theta_avg), "rotated_bgr": rotated,
        "contour_points": edges, "left_tangent": (cos(radians(theta_left)), -sin(radians(theta_left))),
        "right_tangent": (-cos(radians(theta_right)), -sin(radians(theta_right))),
        "warnings": notices, "original_bgr": original.copy(),
    }


def _target(angle, roll, width, height, noise, blur, seed, asymmetry, fraction, pitch):
    if not -180 <= roll <= 180:
        raise ValueError("靶标滚转角须在 −180° 至 180° 之间。")
    if not (0 < fraction < 1 and width > 0 and height > 0 and seed >= 0
            and 0 <= noise < np.inf and 0 <= blur < np.inf):
        raise ValueError("请检查靶标尺寸、位置、噪声和模糊参数。")
    c, s = cos(radians(roll)), sin(radians(roll))
    if pitch is None:
        angles = np.radians([angle+asymmetry/2, angle-asymmetry/2])
        if not (10 < angle < 170 and np.all((angles > 0) & (angles < pi))):
            raise ValueError("靶标角度须在 10° 和 170° 之间。")
        radii = 1/(1-np.cos(angles))
        span = max(radii * np.where(angles < pi/2, np.sin(angles), 1))
    else:
        if not -32 <= pitch <= 32:
            raise ValueError("斜拍靶标俯角须在 −32° 至 32° 之间。")
        if not 2 < angle < 178:
            raise ValueError("斜拍靶标角度须在 2° 和 178° 之间。")
        theta, alpha = radians(angle), radians(abs(pitch))
        depth, ca, sa = cos(theta), cos(alpha), sin(alpha)
        hp = 1-depth*ca if theta >= alpha else sin(theta)*sa
        span = (sin(theta) if angle < 90 else 1)/hp
    drop = min(.42*height, .29*width/span)
    cx, cy = width/2, .71*(height-1)+.5
    if abs(roll) > 18 or fraction != .5:
        normal = min(width/max(abs(s), 1e-12), height/max(abs(c), 1e-12))
        along = (fraction-.5)*min(width/max(abs(c), 1e-12), height/max(abs(s), 1e-12))
        cx, cy = cx-.19*s*normal+c*along, height/2+.19*c*normal+s*along
        clearance = min(cx, width-cx, cy, height-cy)
        margin = min(12, .04*clearance) if fraction == .5 else min(.06*min(width, height), .4*clearance)
        for avail, coeff in ((cx, abs(c)*span+max(0, -s)), (width-cx, abs(c)*span+max(0, s)),
                             (cy, abs(s)*span+max(0, c)), (height-cy, abs(s)*span+max(0, -c))):
            drop = min(drop, (avail-margin)/max(coeff, 1e-12))
        if drop <= 0:
            raise ValueError("液滴无法完整入镜。")
    # Ray tests are confined to a narrow band surrounding the analytic silhouette.
    # Deep interior pixels have identical coverage at all 16 samples.
    y, x = np.ogrid[:height, :width]
    x, y = x+.5-cx, y+.5-cy
    u, up = c*x+s*y, s*x-c*y

    def distance(u, up):
        if pitch is None:
            r = np.where(u < 0, radii[0]*drop, radii[1]*drop)
            return np.hypot(u, up+r-drop)-r
        r = drop/hp
        arc = np.hypot(u, up+r*depth*ca)-r
        if sa == 0:
            return arc
        # For clipped rays use the ellipse's implicit sign. Keep the entire
        # possible transition region in the supersampling pass below.
        foot = np.hypot(u, up/sa)-r*sin(theta)
        return np.where(up*ca < r*depth*sa*sa, foot, arc)

    dist = distance(u, up)
    edge = (abs(up) <= 1) | ((up > 0) & (abs(dist) <= (1 if pitch is None or not sa else 1/sa)))
    gray = np.where((up <= 0) | (dist <= 0), 26, 238).astype(np.uint8)
    uu, vv = u[edge], up[edge]
    dark = np.zeros(len(uu))
    for dx in (-.375, -.125, .125, .375):
        for dy in (-.375, -.125, .125, .375):
            a, b = uu+c*dx+s*dy, vv+s*dx-c*dy
            dark += (b <= 0) | (distance(a, b) <= 0)
    gray[edge] = np.rint(238-212*dark/16)
    if blur:
        gray = cv2.GaussianBlur(gray, (0, 0), blur)
    if noise:
        noisy = gray + np.random.default_rng(seed).normal(0, noise, gray.shape)
        gray = np.clip(noisy.round(), 0, 255).astype(np.uint8)
    return cv2.cvtColor(gray, cv2.COLOR_GRAY2BGR)


def generate_synthetic_droplet_target(
    angle_deg: float, tilt_deg: float = 0.0, size: tuple[int, int] = (640, 480),
    noise_std: float = 1.5, blur_sigma: float = .8, seed: int = 42, asymmetry_deg: float = 0.0,
    center_x_fraction: float = .5,
) -> np.ndarray:
    """以四倍超采样渲染圆弧剪影。非对称量为左角减右角，平均角保持不变。"""
    angle = _finite(angle_deg, "靶标接触角")
    tilt = _finite(tilt_deg, "靶标基线倾角")
    asymmetry = _finite(asymmetry_deg, "左右角差")
    noise = _finite(noise_std, "噪声标准差")
    blur = _finite(blur_sigma, "高斯模糊标准差")
    left, right = angle + asymmetry / 2, angle - asymmetry / 2
    if not (10 < angle < 170 and -180 <= tilt <= 180 and 0 < left < 180 and 0 < right < 180):
        raise ValueError("靶标接触角须在 10° 至 170° 之间，倾角须在 −180° 至 180° 之间，左右角须在 0° 至 180° 之间。")
    if min(noise, blur) < 0:
        raise ValueError("图像噪声和模糊标准差必须为非负数。")
    if not isinstance(size, (list, tuple)) or len(size) != 2 or any(
        not isinstance(value, Integral) or isinstance(value, bool) or value <= 0 for value in size
    ):
        raise ValueError("靶标尺寸须由正整数宽度和高度组成。")
    if not isinstance(seed, Integral) or isinstance(seed, bool) or seed < 0:
        raise ValueError("随机种子须为非负整数。")
    width, height = map(int, size)
    return _target(angle, tilt, width, height, noise, blur, seed, asymmetry, center_x_fraction, None)


def generate_oblique_droplet_target(angle_deg, pitch_deg, roll_deg=0.0, size=(640, 480),
                                    noise_std=1.5, blur_sigma=.8, seed=42):
    """Render a projected spherical cap independently of the inverse fit."""
    return _target(angle_deg, roll_deg, *size, noise_std, blur_sigma, seed, 0, .5, pitch_deg)


DEMO_PRESETS = {
    "control_hydrophobic": {
        "title": "未加助剂对照", "description": "蜡质叶面的高接触角静态示例。", "angle_deg": 108.0, "tilt_deg": 2.2,
    },
    "optimized_wetting": {
        "title": "绿色助剂优化", "description": "加入绿色助剂后液滴铺展的静态示例。", "angle_deg": 38.0, "tilt_deg": -1.5,
    },
    "dynamic_spreading": {
        "title": "动态铺展", "description": "30 秒内由约 96° 下降至约 34° 的八帧合成序列。",
        "theta_0_deg": 96.0, "theta_inf_deg": 31.0, "k_decay_s_inv": .102,
    },
    "tilted_auto_level": {
        "title": "斜拍示例 · 35°", "description": "模拟手机斜持 35° 拍摄的侧视液滴，展示 360° 全方向基线自动识别与叶面扶正。",
        "angle_deg": 76.0, "tilt_deg": 35.0,
    },
}


def _exponential(t, theta_0, theta_inf, k):
    return theta_inf + (theta_0 - theta_inf) * np.exp(-k * t)


def generate_demo_droplet(preset_key="control_hydrophobic") -> dict:
    """生成指定的合成静态图像或带时间戳的动态铺展序列。"""
    if preset_key not in DEMO_PRESETS:
        raise ValueError(f"未知液滴示例：{preset_key}")
    preset = DEMO_PRESETS[preset_key]
    metadata = {key: preset[key] for key in ("title", "description")}
    if "angle_deg" in preset:
        return {"preset_key": preset_key, **metadata,
                "image_bgr": generate_synthetic_droplet_target(preset["angle_deg"], preset["tilt_deg"])}
    times = np.linspace(0, 30, 8)
    angles = _exponential(times, preset["theta_0_deg"], preset["theta_inf_deg"], preset["k_decay_s_inv"])
    return {
        "preset_key": preset_key, **metadata, "timestamps_s": times.tolist(),
        "frames": [generate_synthetic_droplet_target(angle, 1.2, seed=42 + index)
                   for index, angle in enumerate(angles)],
    }


def run_benchmark_calibration(
    angles=(30.0, 60.0, 90.0, 120.0, 150.0), tilts=(0.0, 3.0, -3.0), method="ellipse",
) -> dict:
    """用已知接触角和叶面倾角的解析靶标校验测量误差。"""
    angles, tilts = tuple(angles), tuple(tilts)
    if not angles or not tilts:
        raise ValueError("几何靶标标定至少需要一个接触角和一个倾角。")
    records = []
    for angle in angles:
        for tilt in tilts:
            measured = measure_contact_angle(generate_synthetic_droplet_target(angle, tilt), method=method)
            error = measured["theta_avg"] - float(angle)
            records.append({
                "true_angle_deg": float(angle), "tilt_deg": float(tilt), "measured_angle_deg": measured["theta_avg"],
                "error_deg": error, "abs_error_deg": abs(error), "measured_tilt_deg": measured["baseline_tilt_deg"],
                **{name: measured[name] for name in ("theta_circle", "theta_height_width", "theta_poly_avg")},
            })
    frame = pd.DataFrame(records)
    mae = float(frame["abs_error_deg"].mean())
    maximum = float(frame["abs_error_deg"].max())
    return {"records": records, "records_df": frame, "mae_deg": mae,
            "rmse_deg": sqrt(frame["error_deg"].pow(2).mean()), "max_error_deg": maximum,
            "passed": mae < 1 and maximum < 2}


def analyze_image_sequence(items, *, timestamps_s=None, interval_s=1.0, **measure_kwargs) -> dict:
    """按时间测量每帧接触角，并拟合指数衰减与给出 30 秒角差。"""
    items = list(items)
    if not items:
        raise ValueError("润湿分析至少需要一帧液滴图像。")
    if timestamps_s is None:
        interval = _finite(interval_s, "帧时间间隔")
        if interval <= 0:
            raise ValueError("帧时间间隔必须大于 0。")
        times = np.arange(len(items), dtype=float) * interval
    else:
        times = np.array([_finite(timestamp, "时间戳") for timestamp in timestamps_s])
        if len(times) != len(items) or len(np.unique(times)) != len(times):
            raise ValueError("时间戳须与图像帧一一对应且不能重复。")

    columns = ("theta_avg", "theta_left", "theta_right", "theta_asymmetry", "base_width_px",
               "drop_height_px", "baseline_tilt_deg", "spreading_factor", "wetting_grade", "perspective_mode")
    records = []
    for index, order in enumerate(np.argsort(times)):
        result = measure_contact_angle(items[order], **measure_kwargs)
        records.append({"frame_index": index, "t_s": times[order], **{name: result[name] for name in columns}})
    frames = pd.DataFrame(records)
    if (frames["perspective_mode"] == "TOP_DOWN_FALLBACK").any():
        return dict(frames=frames, has_top_down_fallback=True, can_append_angle=False,
                    perspective_mode="TOP_DOWN_FALLBACK", k_decay_s_inv=None, theta_0_deg=None,
                    theta_inf_deg=None, delta_theta_30s=None, delta_theta_30s_source=None)
    elapsed = frames["t_s"].to_numpy() - frames["t_s"].iloc[0]
    theta = frames["theta_avg"].to_numpy()
    theta_0, theta_inf, k = float(theta[0]), None, None
    if len(theta) >= 3:
        if np.ptp(theta) < 1e-7:
            theta_inf, k = theta_0, 0.0
        else:
            # Scaling time keeps the optimizer well conditioned for short and long sequences.
            duration = elapsed[-1]
            try:
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", OptimizeWarning)
                    params, _ = curve_fit(
                        _exponential, elapsed / duration, theta, p0=(theta[0], theta[-1], 2),
                        bounds=([0, 0, 0], [180, 180, np.inf]), maxfev=5000,
                    )
            except (RuntimeError, ValueError) as error:
                raise RuntimeError("润湿序列的指数衰减模型未能收敛。") from error
            theta_0, theta_inf, scaled_k = map(float, params)
            k = scaled_k / duration
    if elapsed[-1] >= 30:
        delta, source = float(theta[0] - np.interp(30, elapsed, theta)), "实测30s差值"
    elif k is not None:
        delta, source = float(theta_0 - _exponential(30, theta_0, theta_inf, k)), "指数衰减模型推算"
    else:
        delta, source = None, None
    return {"frames": frames, "has_top_down_fallback": False, "k_decay_s_inv": k, "theta_0_deg": theta_0, "theta_inf_deg": theta_inf,
            "delta_theta_30s": delta, "delta_theta_30s_source": source}


def analyze_video(video_path, *, sample_fps=2.0, max_frames=120, **measure_kwargs) -> dict:
    """对视频按指定频率抽帧，再计算动态润湿指标。"""
    from core.camera import extract_video_frames

    frames, times = extract_video_frames(video_path, sample_fps=sample_fps, max_frames=max_frames)
    return analyze_image_sequence(frames, timestamps_s=times, **measure_kwargs)


def _annotation_font(size):
    fonts = Path(os.environ.get("WINDIR", "")) / "Fonts"
    for font in (fonts / "msyh.ttc", fonts / "simhei.ttf", "msyh.ttc", "simhei.ttf", "DejaVuSans.ttf"):
        try:
            return ImageFont.truetype(str(font), size)
        except OSError:
            continue
    return ImageFont.load_default()


def render_annotated_image(image_bgr: np.ndarray | None, result: dict) -> np.ndarray:
    """在校正图像的副本上绘制亚像素边缘、接触点、切线和角度。"""
    rotated = result.get("rotated_bgr", image_bgr)
    painted = _as_bgr(rotated).copy()
    height, width = painted.shape[:2]
    shift = 4

    def pixel(point):
        return tuple(np.rint(np.array(point) * (1 << shift)).astype(int))

    top = result.get("perspective_mode") == "TOP_DOWN_FALLBACK"
    if not top:
        base = result["baseline_y_px"]
        cv2.line(painted, pixel((0, base)), pixel((width - 1, base)), (235, 225, 0), 2, cv2.LINE_AA, shift)
    for point in result["contour_points"]:
        cv2.circle(painted, pixel(point), 11, (40, 252, 54), -1, cv2.LINE_AA, shift)
    ray_length = np.clip(.48 * result["drop_height_px"], 12, 78)
    for side in (() if top else ("left", "right")):
        contact = np.array(result[f"{side}_contact_px"])
        tip = contact + ray_length * np.array(result[f"{side}_tangent"])
        cv2.line(painted, pixel(contact), pixel(tip), (15, 152, 255), 2, cv2.LINE_AA, shift)
        cv2.circle(painted, pixel(contact), 4 << shift, (15, 152, 255), -1, cv2.LINE_AA, shift)

    image = Image.fromarray(cv2.cvtColor(painted, cv2.COLOR_BGR2RGB))
    draw = ImageDraw.Draw(image)
    font = _annotation_font(max(10, min(21, width // 28)))
    labels = (f"θL {result['theta_left']:.2f}°    θR {result['theta_right']:.2f}°",
              f"θavg {result['theta_avg']:.2f}°    Tilt {result['baseline_tilt_deg']:+.2f}°")
    if top:
        labels = ("TOP-DOWN REF", f"Width {result['base_width_px']:.1f} px   Minor {result['drop_height_px']:.1f} px")
    elif result.get("baseline_confidence"):
        mode = "OBLIQUE" if result.get("perspective_mode") == "OBLIQUE_CORRECTED" else "SIDE"
        labels += (f"{mode}   Pitch {result['estimated_pitch_deg']:.1f}°   {result['baseline_confidence']}",)
    try:
        longest = max(draw.textlength(label, font=font) for label in labels)
    except UnicodeEncodeError:
        labels = tuple(label.replace("θ", "Angle ").replace("°", " deg") for label in labels)
        longest = max(draw.textlength(label, font=font) for label in labels)
    line_height = draw.textbbox((0, 0), "θL Ag" if labels[0].startswith("θ") else "Ag", font=font)[3] + 4
    margin = max(3, min(12, width // 45, height // 45))
    draw.rounded_rectangle((margin, margin, margin + int(longest) + 14, margin + len(labels) * line_height + 6),
                           radius=5, fill=(16, 42, 44))
    for index, text in enumerate(labels):
        draw.text((margin + 7, margin + 2 + index * line_height), text, font=font, fill=(244, 252, 250))
    return cv2.cvtColor(np.asarray(image), cv2.COLOR_RGB2BGR)
