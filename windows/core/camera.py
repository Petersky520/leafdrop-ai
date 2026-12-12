"""本地图像、视频与摄像头输入。"""

from math import floor, isfinite
from numbers import Integral, Real
from pathlib import Path
import os
import re
import shutil
from tempfile import gettempdir
from uuid import uuid4

import cv2
import numpy as np

from core.contact_angle import read_image_bgr


IMAGE_EXTENSIONS = (".png", ".jpg", ".jpeg", ".bmp", ".tif", ".tiff", ".webp")
_NATURAL_PARTS = re.compile(r"(\d+)")
_TEMP_EXTENSIONS = {".tmp", ".part"}


def _natural_key(path):
    return tuple(int(part) if part.isdecimal() else part
                 for part in _NATURAL_PARTS.split(path.name.casefold())), path.name


def list_image_files(folder: str | Path) -> list[Path]:
    """列出目录内的图片，按名称中的数字进行自然排序。"""
    folder = Path(folder)
    try:
        return sorted(
            (path for path in folder.iterdir() if path.suffix.casefold() in IMAGE_EXTENSIONS and path.is_file()),
            key=_natural_key,
        )
    except OSError as error:
        raise ValueError(f"无法读取图片目录：{folder}") from error


def load_image_bgr(path: str | Path) -> np.ndarray:
    """用支持中文路径的解码器加载 BGR 图片。"""
    return read_image_bgr(path)


def _release(capture):
    if capture is not None:
        try:
            capture.release()
        except (cv2.error, OSError, RuntimeError):
            pass


def _open_video(path):
    capture = None
    try:
        capture = cv2.VideoCapture(str(path))
        if capture.isOpened():
            return capture
    except (cv2.error, OSError):
        pass
    _release(capture)
    return None


def _short_windows_path(path):
    if os.name != "nt" or str(path).isascii():
        return path
    # Some Windows OpenCV backends still pass a narrow path to the decoder.
    import ctypes
    from ctypes import wintypes

    convert = ctypes.windll.kernel32.GetShortPathNameW
    convert.argtypes = (wintypes.LPCWSTR, wintypes.LPWSTR, wintypes.DWORD)
    convert.restype = wintypes.DWORD
    length = convert(str(path), None, 0)
    if length:
        buffer = ctypes.create_unicode_buffer(length)
        if convert(str(path), buffer, length):
            return Path(buffer.value)
    return path


def _sample_video(capture, sample_fps, max_frames):
    frames, timestamps = [], []
    try:
        native_fps = capture.get(cv2.CAP_PROP_FPS)
        known_rate = isfinite(native_fps) and native_fps > 0
        interval = 1 / (min(native_fps, sample_fps) if known_rate else sample_fps)
        tolerance = min(1e-9, interval / 1000)
        next_time, previous_time, index = 0.0, -1.0, 0
        while len(frames) < max_frames:
            ok, frame = capture.read()
            if not ok or frame is None or not frame.size:
                break
            time = index / native_fps if known_rate else capture.get(cv2.CAP_PROP_POS_MSEC) / 1000
            if not isfinite(time) or time <= previous_time:
                raise ValueError("视频缺少有效帧率和连续时间戳，无法等间隔抽帧。")
            if time + tolerance >= next_time:
                frames.append(frame)
                timestamps.append(time)
                next_time = (floor((time + tolerance) / interval) + 1) * interval
            index += 1
            previous_time = time
    except cv2.error as error:
        raise ValueError("视频帧解码失败。") from error
    finally:
        _release(capture)
    if not frames:
        raise ValueError("视频中没有可解码的有效图像帧。")
    return frames, timestamps


def extract_video_frames(
    video_path: str | Path, *, sample_fps: float = 2.0, max_frames: int = 120,
) -> tuple[list[np.ndarray], list[float]]:
    """从视频按时间间隔抽帧。必要时从临时副本解码中文路径的视频。"""
    path = Path(video_path).resolve()
    if not path.is_file():
        raise ValueError(f"视频文件不存在：{path}")
    if not isinstance(sample_fps, Real) or isinstance(sample_fps, bool) or not isfinite(sample_fps) or sample_fps <= 0:
        raise ValueError("抽帧频率须为正的有限数值。")
    if not isinstance(max_frames, Integral) or isinstance(max_frames, bool) or max_frames <= 0:
        raise ValueError("最大抽帧数须为正整数。")
    capture = _open_video(path)
    if capture is not None:
        return _sample_video(capture, sample_fps, max_frames)
    if not str(path).isascii():
        suffix = path.suffix if path.suffix.isascii() else ""
        directory = Path(gettempdir()) / f"leafdrop-video-{uuid4().hex}"
        copy = directory / f"sample{suffix}"
        try:
            # Use the default directory mode to inherit the Windows temp directory's ACL.
            directory.mkdir()
            try:
                shutil.copyfile(path, copy)
                capture = _open_video(_short_windows_path(copy))
                if capture is not None:
                    return _sample_video(capture, sample_fps, max_frames)
            finally:
                copy.unlink(missing_ok=True)
                directory.rmdir()
        except OSError as error:
            raise ValueError(f"无法创建或清理视频临时副本：{path}") from error
    raise ValueError(f"无法打开视频，请检查视频格式和文件完整性：{path}")


def list_camera_devices(max_index: int = 4) -> list[dict]:
    """安全探测前 max_index 个摄像头索引，返回可打开的设备。"""
    if not isinstance(max_index, Integral) or isinstance(max_index, bool) or max_index <= 0:
        return []
    devices = []
    for index in range(max_index):
        capture = None
        try:
            capture = cv2.VideoCapture(index)
            if capture.isOpened():
                devices.append({"index": index, "name": f"摄像头 {index}"})
        except (cv2.error, OSError, RuntimeError):
            continue
        finally:
            _release(capture)
    return devices


def capture_camera_frame(device_index: int = 0) -> np.ndarray:
    """从指定摄像头获取一帧 BGR 图像，并立即释放设备。"""
    if not isinstance(device_index, Integral) or isinstance(device_index, bool) or device_index < 0:
        raise RuntimeError("摄像头索引须为非负整数。")
    capture = None
    try:
        capture = cv2.VideoCapture(int(device_index))
        if not capture.isOpened():
            raise RuntimeError(f"无法打开摄像头 {device_index}，请检查设备连接。")
        ok, frame = capture.read()
        if not ok or frame is None or not frame.size:
            raise RuntimeError(f"摄像头 {device_index} 未能抓拍有效图像。")
        return frame
    except (cv2.error, OSError) as error:
        raise RuntimeError(f"摄像头 {device_index} 抓拍失败。") from error
    finally:
        _release(capture)


class FolderDropTracker:
    """以修改时间和大小识别监控目录中已落盘的新图片。"""

    def __init__(self, folder: str | Path):
        self.folder = Path(folder).resolve()
        self._signatures: dict[Path, tuple[int, int]] = {}

    def scan_new_files(self) -> list[Path]:
        """按自然顺序返回自上次扫描后新增或修改的非空图片。"""
        current, changed = {}, []
        for path in list_image_files(self.folder):
            if _TEMP_EXTENSIONS.intersection(suffix.casefold() for suffix in path.suffixes):
                continue
            try:
                stat = path.stat()
            except OSError:
                continue
            if not stat.st_size:
                continue
            signature = stat.st_mtime_ns, stat.st_size
            current[path] = signature
            if self._signatures.get(path) != signature:
                changed.append(path)
        self._signatures = current
        return changed
