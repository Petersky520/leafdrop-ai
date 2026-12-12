"""研究工作台的 Qt 样式与生态风险、润湿等级配色。"""

from os import environ
from pathlib import Path

from PySide6.QtGui import QFontDatabase

from core.contact_angle import WETTING_GRADES


PRIMARY = "#0F766E"
ACCENT = "#B45309"
CANVAS = "#F4F7F6"
INK = "#183535"
MUTED = "#4E6965"
LINE = "#D4E3DF"
TEAL_LIGHT = "#E8F5F1"

ECO_TIER_COLORS = {
    "低毒绿标": ("#095A38", "#D2F3E3"),
    "中等关注": ("#654B09", "#FFF1B6"),
    "高生态风险": ("#85212E", "#FFE1E5"),
}
WETTING_TIER_COLORS = dict(zip(WETTING_GRADES, (
    ("#0B6472", "#D9F4FA"),
    ("#095A38", "#D2F3E3"),
    ("#4B5F28", "#EDF3D9"),
    ("#754308", "#FCE9CD"),
    ("#85212E", "#FFE1E5"),
)))
WETTING_TIER_COLORS["顶视铺展参考"] = ("#754308", "#FFF1D9")
TIER_COLORS = {**ECO_TIER_COLORS, **WETTING_TIER_COLORS}


def prepare_qt_fonts():
    """让 Windows 的 Qt offscreen 插件也能找到本地中英文界面字体。"""
    families = set(QFontDatabase.families())
    if families.intersection(("Microsoft YaHei UI", "Microsoft YaHei", "SimHei", "Noto Sans CJK SC")):
        return
    fonts = Path(environ.get("WINDIR") or environ.get("SYSTEMROOT", "")) / "Fonts"
    for files in (("msyh.ttc", "msyhbd.ttc"), ("simhei.ttf",)):
        regular = fonts / files[0]
        if regular.is_file() and QFontDatabase.addApplicationFont(str(regular)) >= 0:
            for filename in files[1:]:
                if (bold := fonts / filename).is_file():
                    QFontDatabase.addApplicationFont(str(bold))
            return


APP_QSS = f"""
QWidget {{
    color: {INK};
    font-family: "Microsoft YaHei UI", "Microsoft YaHei", "SimHei", "Noto Sans CJK SC", "Segoe UI";
    font-size: 13px;
}}
QMainWindow, QWidget#workspace, QScrollArea, QTabWidget::pane {{
    background: {CANVAS};
}}
QScrollArea {{ border: none; }}
QFrame#brand {{
    background: qlineargradient(x1:0, y1:0, x2:1, y2:0,
        stop:0 #0B3E3D, stop:0.55 #0E615A, stop:1 #0F766E);
    border-radius: 12px;
}}
QLabel#brandTitle {{ color: white; font-size: 29px; font-weight: 700; }}
QLabel#brandSubtitle {{ color: #E3F7F3; font-size: 14px; }}
QFrame#card, QGroupBox {{
    background: white;
    border: 1px solid {LINE};
    border-radius: 9px;
}}
QGroupBox {{ margin-top: 9px; padding: 12px 8px 8px; font-weight: 600; }}
QGroupBox::title {{ subcontrol-origin: margin; left: 8px; padding: 0 5px; }}
QFrame#kpi {{
    background: {TEAL_LIGHT};
    border: 1px solid {LINE};
    border-left: 3px solid {PRIMARY};
    border-radius: 7px;
}}
QLabel#heading {{ font-size: 17px; font-weight: 700; }}
QLabel#kpiTitle {{ color: {MUTED}; font-weight: 600; }}
QLabel#kpiValue {{ color: {INK}; font-size: 22px; font-weight: 700; }}
QLabel#muted {{ color: {MUTED}; }}
QLabel#notice, QLabel#warning, QLabel#error {{ border-radius: 5px; padding: 6px 9px; }}
QLabel#notice {{ background: {TEAL_LIGHT}; color: #0C534E; }}
QLabel#warning {{ background: #FFF1D9; color: #754308; }}
QLabel#error {{ background: #FFE1E5; color: #85212E; }}
QLabel#dropPreview {{ background: #EDF4F2; color: {MUTED}; border-radius: 5px; }}
QTabWidget::pane {{ border: 1px solid {LINE}; border-radius: 7px; }}
QTabBar::tab {{
    background: #EAF1EF; border: 1px solid {LINE};
    border-top-left-radius: 6px; border-top-right-radius: 6px;
    padding: 8px 12px; margin-right: 2px; color: {MUTED};
}}
QTabBar::tab:selected {{ background: white; color: {PRIMARY}; border-top: 2px solid {PRIMARY}; }}
QTabBar::tab:hover:!selected {{ background: {TEAL_LIGHT}; }}
QPushButton, QToolButton {{
    background: white; border: 1px solid #B6D0CA;
    border-radius: 5px; padding: 6px 10px;
}}
QPushButton:hover, QToolButton:hover {{ background: {TEAL_LIGHT}; border-color: {PRIMARY}; }}
QPushButton:focus, QToolButton:focus {{ border-color: {PRIMARY}; }}
QPushButton[primary="true"] {{
    background: {PRIMARY}; border-color: {PRIMARY}; color: white; font-weight: 600;
}}
QPushButton[primary="true"]:hover {{ background: #095B54; }}
QPushButton[primary="true"]:focus {{ border-color: {INK}; }}
QPushButton:disabled, QToolButton:disabled, QPushButton[primary="true"]:disabled {{
    background: #EDF2F0; color: #6F807C; border-color: {LINE};
}}
QPlainTextEdit, QLineEdit, QComboBox, QSpinBox, QDoubleSpinBox {{
    background: white; border: 1px solid #B6D0CA; border-radius: 5px; padding: 5px;
    selection-background-color: {PRIMARY};
}}
QPlainTextEdit:focus, QLineEdit:focus, QComboBox:focus, QSpinBox:focus, QDoubleSpinBox:focus {{ border-color: {PRIMARY}; }}
QComboBox QAbstractItemView {{ background: white; selection-background-color: {PRIMARY}; }}
QTableWidget, QListWidget {{
    background: white; alternate-background-color: #F5F9F8;
    border: 1px solid {LINE}; border-radius: 5px;
    selection-background-color: #CBEAE3; selection-color: {INK};
}}
QHeaderView::section {{
    background: #E4F1ED; color: {INK}; border: 0;
    border-right: 1px solid {LINE}; padding: 6px; font-weight: 600;
}}
QSlider::groove:horizontal {{ height: 5px; border-radius: 2px; background: {LINE}; }}
QSlider::sub-page:horizontal {{ background: {PRIMARY}; border-radius: 2px; }}
QSlider::handle:horizontal {{
    width: 14px; background: white; border: 2px solid {PRIMARY};
    border-radius: 7px; margin: -5px 0;
}}
QMenuBar, QMenu, QStatusBar {{ background: {CANVAS}; }}
QMenu::item:selected, QMenuBar::item:selected {{ background: {TEAL_LIGHT}; }}
"""
