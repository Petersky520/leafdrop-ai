"""解析靶标精度、动态润湿与本地采集回归测试。"""

from math import radians, tan
import os

import cv2
import numpy as np
import pytest

from core import camera
from core.camera import FolderDropTracker, capture_camera_frame, extract_video_frames, list_camera_devices
from core.contact_angle import (
    DEMO_PRESETS,
    FIT_METHODS,
    analyze_image_sequence,
    analyze_video,
    classify_wetting_grade,
    generate_demo_droplet,
    generate_synthetic_droplet_target,
    measure_contact_angle,
    read_image_bgr,
    render_annotated_image,
    run_benchmark_calibration,
    write_image_png,
)


@pytest.mark.parametrize("angle", (30, 60, 90, 120, 150))
@pytest.mark.parametrize("tilt", (0.0, 3.0, -3.0))
def test_subpixel_contact_angle_calibration(angle, tilt):
    measurement = measure_contact_angle(generate_synthetic_droplet_target(angle, tilt))
    assert abs(measurement["theta_avg"] - angle) < 2.0
    assert measurement["baseline_tilt_deg"] == pytest.approx(tilt, abs=.08)
    assert measurement["contour_points"].dtype == np.float64
    assert measurement["contour_points"].shape[1] == 2
    assert measurement["left_contact_px"][1] == measurement["right_contact_px"][1] == measurement["baseline_y_px"]
    assert measurement["right_contact_px"][0] - measurement["left_contact_px"][0] == measurement["base_width_px"]


def test_standard_target_grid_passes():
    result = run_benchmark_calibration()
    assert len(result["records"]) == len(result["records_df"]) == 15
    assert result["mae_deg"] < 1 and result["max_error_deg"] < 2
    assert result["mae_deg"] <= result["rmse_deg"] <= result["max_error_deg"]
    assert result["passed"] is True


@pytest.mark.parametrize("angle", (38, 75, 108))
def test_fitting_methods_agree_and_select_main_result(angle):
    image = generate_synthetic_droplet_target(angle, tilt_deg=1.5)
    for method in FIT_METHODS:
        measurement = measure_contact_angle(image, method=method)
        angle_key = "theta_" + method + ("_avg" if method in ("ellipse", "polynomial") else "")
        angle_key = angle_key.replace("theta_polynomial", "theta_poly")
        assert measurement["method"] == method
        assert measurement["theta_avg"] == pytest.approx(measurement[angle_key])
        assert measurement["theta_avg"] == pytest.approx(angle, abs=2.5)
        width, height = measurement["base_width_px"], measurement["drop_height_px"]
        assert measurement["aspect_ratio"] == pytest.approx(height / width)
        assert measurement["spreading_factor"] == pytest.approx(width / (height * (3 * (width / 2)**2 + height**2))**(1 / 3))


def test_asymmetric_target_preserves_left_and_right_angles():
    measurement = measure_contact_angle(generate_synthetic_droplet_target(80, tilt_deg=2, asymmetry_deg=24))
    assert measurement["theta_left"] == pytest.approx(92, abs=3)
    assert measurement["theta_right"] == pytest.approx(68, abs=3)
    assert measurement["theta_asymmetry"] > 18
    assert measurement["theta_poly_left"] > measurement["theta_poly_right"]


def test_roi_manual_baseline_and_offsets():
    image = generate_synthetic_droplet_target(72, tilt_deg=2.6)
    pivot_x, pivot_y = (image.shape[1] - 1) / 2, .71 * (image.shape[0] - 1)
    slope = tan(radians(2.6))
    manual = ((pivot_x - 200, pivot_y - 200 * slope), (pivot_x + 200, pivot_y + 200 * slope))
    roi = (32, 12, 576, 420)
    original = measure_contact_angle(image, roi=roi, manual_baseline=manual)
    changed = measure_contact_angle(image, roi=roi, manual_baseline=manual,
                                   baseline_y_offset_px=5.0, baseline_tilt_offset_deg=-1.1)
    assert original["theta_avg"] == pytest.approx(72, abs=.5)
    assert changed["baseline_tilt_deg"] == pytest.approx(1.5, abs=1e-10)
    assert changed["baseline_y_px"] == pytest.approx(pivot_y - roi[1] + 5, abs=1e-10)
    assert changed["theta_avg"] > original["theta_avg"] + .5
    assert changed["rotated_bgr"].shape == (roi[3], roi[2], 3)


def test_bright_polarity_and_alpha_channel():
    image = generate_synthetic_droplet_target(105, -3)
    bright_gray = 255 - cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
    bright_bgra = cv2.cvtColor(bright_gray, cv2.COLOR_GRAY2BGRA)
    for source in (bright_gray, bright_bgra):
        result = measure_contact_angle(source, polarity="bright_drop")
        assert result["polarity"] == "bright_drop"
        assert result["theta_avg"] == pytest.approx(105, abs=.4)


def test_unicode_png_round_trip_and_annotation(workspace_tmp):
    folder = workspace_tmp / "叶片 图像"
    folder.mkdir()
    path = folder / "倾斜靶标 01.png"
    image = generate_synthetic_droplet_target(62, 2.0)
    assert write_image_png(path, image) == path
    np.testing.assert_array_equal(read_image_bgr(path), image)
    result = measure_contact_angle(path)
    original = result["rotated_bgr"].copy()
    annotated = render_annotated_image(None, result)
    assert annotated.shape == image.shape
    assert np.count_nonzero(annotated != original) > 500
    np.testing.assert_array_equal(result["rotated_bgr"], original)


def test_corrupt_missing_and_empty_images(workspace_tmp):
    missing = workspace_tmp / "不存在.png"
    bad = workspace_tmp / "坏文件.png"
    empty = workspace_tmp / "空文件.png"
    bad.write_bytes(b"invalid image data")
    empty.touch()
    for path, message in ((missing, "不存在"), (bad, "解码"), (empty, "为空")):
        with pytest.raises(ValueError, match=message):
            measure_contact_angle(path)


@pytest.mark.parametrize("value", (0, 73, 255))
def test_uniform_images_have_no_measurable_contour(value):
    with pytest.raises(ValueError, match="对比度"):
        measure_contact_angle(np.full((120, 180), value, np.uint8))


@pytest.mark.parametrize(("params", "message"), (
    ({"polarity": "unknown"}, "极性"), ({"method": "unknown"}, "方法"),
    ({"roi": (0, 0, 900, 100)}, "ROI"), ({"roi": (1.5, 0, 40, 80)}, "ROI"),
    ({"manual_baseline": ((5, 20), (5, 40))}, "手动基线"),
    ({"manual_baseline": ((20,), (40,))}, "手动基线"),
    ({"baseline_tilt_offset_deg": float("nan")}, "有限"),
))
def test_invalid_measurement_parameters(params, message):
    with pytest.raises(ValueError, match=message):
        measure_contact_angle(np.zeros((160, 240, 3), np.uint8), **params)


def test_grading_boundaries():
    assert classify_wetting_grade(9.99) == "超亲水 (<10°)"
    assert classify_wetting_grade(10) == "易润湿铺展 (10°–60°)"
    assert classify_wetting_grade(60) == "中等润湿 (60°–90°)"
    assert classify_wetting_grade(90) == "疏水易滚落 (90°–150°)"
    assert classify_wetting_grade(150) == "超疏水不润湿 (>=150°)"


@pytest.mark.parametrize(("preset", "angle", "tilt"), (
    ("control_hydrophobic", 108, 2.2), ("optimized_wetting", 38, -1.5),
))
def test_still_droplet_presets(preset, angle, tilt):
    demo = generate_demo_droplet(preset)
    assert demo["title"] and demo["description"] and demo["preset_key"] == preset
    result = measure_contact_angle(demo["image_bgr"])
    assert result["theta_avg"] == pytest.approx(angle, abs=.5)
    assert result["baseline_tilt_deg"] == pytest.approx(tilt, abs=.08)


def test_dynamic_preset_measured_and_extrapolated_angle_drops():
    preset = DEMO_PRESETS["dynamic_spreading"]
    demo = generate_demo_droplet("dynamic_spreading")
    frames, times = demo["frames"], demo["timestamps_s"]
    assert len(frames) == len(times) == 8
    assert (times[0], times[-1]) == (0.0, 30.0)
    measured = analyze_image_sequence(frames[::-1], timestamps_s=times[::-1])
    fitted = analyze_image_sequence(frames[:6], timestamps_s=times[:6])
    delta = (preset["theta_0_deg"] - preset["theta_inf_deg"]) * (1 - np.exp(-preset["k_decay_s_inv"] * 30))
    assert measured["frames"]["t_s"].tolist() == times
    assert np.all(np.diff(measured["frames"]["theta_avg"]) < 0)
    for output in (measured, fitted):
        assert output["k_decay_s_inv"] == pytest.approx(preset["k_decay_s_inv"], abs=.008)
        assert output["delta_theta_30s"] == pytest.approx(delta, abs=.6)
    assert measured["delta_theta_30s_source"] == "实测30s差值"
    assert fitted["delta_theta_30s_source"] == "指数衰减模型推算"


def test_video_analysis_of_unicode_path(workspace_tmp, monkeypatch):
    fps, count, k = 6, 19, .42
    size = (320, 240)
    staging = workspace_tmp / "recording.avi"
    writer = cv2.VideoWriter(os.path.relpath(staging), cv2.VideoWriter_fourcc(*"MJPG"), fps, size)
    assert writer.isOpened(), "OpenCV should provide an MJPEG AVI encoder"
    try:
        for index in range(count):
            angle = 35 + 57 * np.exp(-k * index / fps)
            writer.write(generate_synthetic_droplet_target(angle, 1.2, size=size, seed=index))
    finally:
        writer.release()
    destination = workspace_tmp / "叶片 动态润湿.avi"
    staging.replace(destination)
    _, times = extract_video_frames(destination, sample_fps=2, max_frames=3)
    assert times == pytest.approx([0, .5, 1])

    native_open = camera._open_video
    attempts = []

    def reopen(path):
        attempts.append(path)
        return None if path == destination else native_open(path)

    monkeypatch.setattr(camera, "_open_video", reopen)
    result = analyze_video(destination, sample_fps=2)
    assert len(attempts) == 2 and attempts[0] == destination
    assert not attempts[1].exists() and destination.exists()
    assert len(result["frames"]) == 7
    assert result["k_decay_s_inv"] == pytest.approx(k, abs=.08)
    assert result["delta_theta_30s"] == pytest.approx(57, abs=4)
    assert result["delta_theta_30s_source"] == "指数衰减模型推算"


def test_camera_enumeration_and_unavailable_capture():
    devices = list_camera_devices(max_index=2)
    assert isinstance(devices, list)
    assert all(device["index"] in (0, 1) and device["name"] for device in devices)
    with pytest.raises(RuntimeError, match="摄像头"):
        capture_camera_frame(99)


def test_folder_drop_tracks_new_and_modified_images(workspace_tmp):
    tracker = FolderDropTracker(workspace_tmp)
    image = generate_synthetic_droplet_target(74, size=(160, 120))
    pending = workspace_tmp / "帧2.PNG"
    pending.touch()
    (workspace_tmp / "帧1.png.part").write_bytes(b"unfinished")
    (workspace_tmp / "帧1.tmp.png").write_bytes(b"unfinished")
    assert tracker.scan_new_files() == []
    write_image_png(workspace_tmp / "帧10.png", image)
    write_image_png(pending, image)
    assert [path.name for path in tracker.scan_new_files()] == ["帧2.PNG", "帧10.png"]
    assert tracker.scan_new_files() == []
    write_image_png(pending, image[:80])
    assert tracker.scan_new_files() == [pending]
    assert tracker.scan_new_files() == []


@pytest.mark.parametrize("roll", (-179, -125, -90, -44, 35, 90, 127, 180))
def test_omni_baseline_and_roll(roll):
    m = measure_contact_angle(generate_synthetic_droplet_target(76, roll))
    assert abs((m["orientation_correction_deg"] - roll + 180) % 360 - 180) < .1
    assert abs(m["baseline_tilt_deg"]) <= 45
    assert m["theta_avg"] == pytest.approx(76, abs=.5)
    assert m["baseline_confidence"] in ("HIGH", "MEDIUM", "LOW")
    assert m["perspective_mode"] == "SIDE_VIEW" and m["can_append_angle"]
    assert m["baseline_method_note"] and m["apparent_theta_avg"] is None


def test_roll_demo_needle_and_boundary():
    from core.omni_baseline import refine_contact_knees

    im = generate_demo_droplet("tilted_auto_level")["image_bgr"]
    m = measure_contact_angle(im)
    assert m["baseline_tilt_deg"] == pytest.approx(35, abs=.1)
    with pytest.raises(ValueError, match="液滴轮廓触及图像或 ROI 边界"):
        measure_contact_angle(im, roi=(200, 0, 440, 480))
    im = generate_synthetic_droplet_target(76)
    im[:5] = 0
    im[:250, 318:323] = 0
    assert measure_contact_angle(im)["theta_avg"] == pytest.approx(76, abs=.5)
    line = np.array([1, 0, 300])
    assert refine_contact_knees(line, np.empty((0, 2)), line, 10, 2010, 80) is line


def test_exif_transpose_and_close(workspace_tmp):
    from PIL import Image

    path = workspace_tmp / "带 方向.png"
    pixels = np.zeros((24, 70, 3), dtype=np.uint8)
    pixels[:5] = [255, 10, 20]
    exif = Image.Exif()
    exif[274] = 6
    Image.fromarray(pixels).save(path, exif=exif)
    np.testing.assert_array_equal(read_image_bgr(path), np.rot90(pixels, -1)[:, :, ::-1])
    path.unlink()


@pytest.mark.parametrize("pitch", (-32, -4, -3.99, 0, 4, 24, 32, 32.01, -70, 90))
def test_pitch_thresholds(pitch):
    from core.contact_angle import generate_oblique_droplet_target, correct_oblique_contact_angle

    im = generate_oblique_droplet_target(50, min(32, abs(pitch)), 35)
    m = measure_contact_angle(im, camera_pitch_deg=pitch)
    assert m["estimated_pitch_deg"] == pitch
    if abs(pitch) < 4:
        assert m["perspective_mode"] == "SIDE_VIEW"
    elif abs(pitch) <= 32:
        assert m["perspective_mode"] == "OBLIQUE_CORRECTED"
        assert m["theta_avg"] == pytest.approx(50, abs=.7)
        assert m["theta_avg"] == correct_oblique_contact_angle(m["apparent_theta_avg"], pitch)
        assert render_annotated_image(None, m).shape == m["rotated_bgr"].shape
    else:
        assert m["perspective_mode"] == "TOP_DOWN_FALLBACK" and not m["can_append_angle"]
        with pytest.raises(ValueError, match="32"):
            measure_contact_angle(im, camera_pitch_deg=pitch, allow_top_down_fallback=False)


def test_automatic_pitch_with_projection():
    from core.contact_angle import generate_oblique_droplet_target

    im = generate_oblique_droplet_target(50, 24, 35)
    m = measure_contact_angle(im)
    assert m["estimated_pitch_deg"] == pytest.approx(24, abs=1)
    assert m["theta_avg"] == pytest.approx(50, abs=.6)
    assert measure_contact_angle(im, baseline_y_offset_px=1)["estimated_pitch_deg"] == 0
    with pytest.raises(ValueError, match="俯角"):
        measure_contact_angle(im, camera_pitch_deg=91)


def test_top_down_closed_spot_sequence_and_annotation(monkeypatch):
    from core.contact_angle import TOP_DOWN_GRADE, WETTING_GRADES

    spot = np.full((300, 400), 242, np.uint8)
    cv2.ellipse(spot, (210, 140), (80, 40), 27, 0, 360, 15, -1)
    m = measure_contact_angle(spot)
    assert len(WETTING_GRADES) == 5 and m["wetting_grade"] == TOP_DOWN_GRADE
    assert m["perspective_mode"] == "TOP_DOWN_FALLBACK" and not m["can_append_angle"]
    assert m["base_width_px"] == pytest.approx(2*np.sqrt(80*40), abs=2)
    assert m["drop_height_px"] == pytest.approx(80, abs=2)
    assert all(m[k] == 0 and type(m[k]) is float for k in ("theta_left", "theta_right", "theta_avg"))
    with pytest.raises(ValueError):
        measure_contact_angle(spot, allow_top_down_fallback=False)
    with pytest.raises(ValueError, match="边界"):
        measure_contact_angle(spot[:, 185:])
    side = generate_synthetic_droplet_target(85)
    seq = analyze_image_sequence([side, spot, side], interval_s=15)
    assert seq["has_top_down_fallback"] and not seq["can_append_angle"]
    assert seq["frames"].perspective_mode.tolist() == ["SIDE_VIEW", "TOP_DOWN_FALLBACK", "SIDE_VIEW"]
    assert all(seq[k] is None for k in ("k_decay_s_inv", "theta_inf_deg", "delta_theta_30s", "delta_theta_30s_source"))
    monkeypatch.setattr(cv2, "line", lambda *a: pytest.fail("顶视不可绘制基线或切线"))
    assert render_annotated_image(None, m).shape == (300, 400, 3)


def test_measurement_accepts_legacy_keyword_and_bgr_keyword():
    image = generate_synthetic_droplet_target(67)
    assert measure_contact_angle(image_or_path=image)["theta_avg"] == measure_contact_angle(image_bgr=image)["theta_avg"]
    with pytest.raises(ValueError):
        measure_contact_angle(image, image_or_path=image)
