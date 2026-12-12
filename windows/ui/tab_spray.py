"""Offline leaf droplet inspection, independent of the formulation table."""
import cv2
from PySide6.QtCore import Qt, QRect, Signal
from PySide6.QtGui import QImage, QPixmap
from PySide6.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout, QLabel, QSpinBox,
                               QCheckBox, QRubberBand)
from core.spray_report import inspect_photo, describe, report_html
from ui.widgets import button, card, label, decimal_input, save_with_dialog, AsyncTaskRunner


class Preview(QLabel):
    select = Signal(object)

    def __init__(self):
        super().__init__('打开绿叶照片，或载入合成示例')
        self.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.setMinimumHeight(180)
        self.setMinimumWidth(100)
        self.band = QRubberBand(QRubberBand.Shape.Rectangle,self)
        self.original = None
        self.start = None

    def display(self, bgr):
        h,w = bgr.shape[:2]
        self.original = QPixmap.fromImage(QImage(bgr.data,w,h,bgr.strides[0],QImage.Format.Format_BGR888))
        self.refresh()

    def refresh(self):
        if self.original:
            self.setPixmap(self.original.scaled(self.size(),Qt.AspectRatioMode.KeepAspectRatio,
                                                Qt.TransformationMode.SmoothTransformation))

    def resizeEvent(self,event):
        self.refresh()

    def mousePressEvent(self,event):
        if self.original and event.button()==Qt.MouseButton.LeftButton:
            self.start = event.pos()
            self.band.setGeometry(QRect(self.start,self.start))
            self.band.show()

    def mouseMoveEvent(self,event):
        if self.start is not None:
            self.band.setGeometry(QRect(self.start,event.pos()).normalized())

    def mouseReleaseEvent(self,event):
        if self.start is None or not self.original:
            return
        self.band.hide()
        rect = QRect(self.start,event.pos()).normalized()
        self.start = None
        pw,ph = self.pixmap().width(),self.pixmap().height()
        x,y = (self.width()-pw)//2,(self.height()-ph)//2
        rect = rect.intersected(QRect(x,y,pw,ph))
        if rect.isEmpty():
            return
        sx,sy = self.original.width()/pw,self.original.height()/ph
        self.select.emit((int((rect.x()-x)*sx),int((rect.y()-y)*sy),
                          round(rect.width()*sx),round(rect.height()*sy)))


class SprayPanel(QWidget):
    ask = Signal()
    def __init__(self):
        super().__init__()
        self.runner=AsyncTaskRunner(self)
        self.runner.succeeded.connect(self.ready)
        self.runner.failed.connect(self.failed)
        self.report = ''
        self.available = False
        self.runner.finished.connect(lambda:self.setEnabled(True))
        self.base=self.result=self.full=self.reference=None
        self.excluded=[]
        layout=QVBoxLayout(self)
        box,controls=card('智能叶面雾滴分析  ·  投影估算')
        layout.addWidget(box)
        def row(*items):
            line=QHBoxLayout()
            for item in items:
                line.addWidget(item)
            controls.addLayout(line)
        self.cut=QSpinBox()
        self.cut.setRange(1,100)
        self.cut.setValue(26)
        self.area=QSpinBox()
        self.area.setRange(1,100000)
        self.area.setValue(20)
        self.scale=decimal_input(0,maximum=100000,decimals=3)
        self.scale.setSpecialValueText('未标定')
        self.scale.valueChanged.connect(self.update_view)
        self.ids=QCheckBox('编号')
        self.ids.setChecked(True)
        self.ids.toggled.connect(self.update_view)
        row(button('恢复全图',lambda:self.run(self.full)),button('撤销排除',self.undo),
            button('设为对照',self.pin),button('保存 PNG',self.png),button('导出 CSV',self.csv))
        row(label('亮度差'),self.cut,label('最小面积 px²'),self.area,
            button('重新检测',self.repeat),label('分析像素/mm'),self.scale,self.ids)
        self.status=label('请尽量垂直拍摄单片绿叶。')
        self.status.setTextFormat(Qt.TextFormat.PlainText)
        controls.addWidget(self.status)
        self.actions=QWidget()
        line=QHBoxLayout(self.actions)
        line.setContentsMargins(0,0,0,0)
        for item in (button('查看完整分析',self.show_report),button('保存图文报告',self.save_report),
                     button('Agent 解读统计',lambda:self.ask.emit(),primary=True)):
            line.addWidget(item)
        self.actions.setEnabled(False)
        controls.addWidget(self.actions)
        self.preview=Preview()
        self.preview.select.connect(self.select)
        layout.addWidget(self.preview,1)
        info,footer=card()
        self.metrics=label('黄色边界为亮斑候选，暗区不计入叶面积。','heading')
        self.grid=label('')
        self.compare=label('')
        for field in (self.metrics,self.grid,self.compare):
            footer.addWidget(field)
        footer.addWidget(label('拖框裁出单叶，点击黄色候选内部排除误检。重检会清空排除记录。暗区不计入；高光、叶脉、重叠可导致偏差。仅估算投影，不测接触角。'))
        layout.addWidget(info)

    def repeat(self):
        if self.result:
            self.run(self.result.image)

    def run(self,source):
        if source is None or self.runner.busy:
            return
        cut,area=self.cut.value(),self.area.value()
        self.status.setText('正在提取叶区与候选…')
        self.setEnabled(False)
        self.available=False
        self.actions.setEnabled(False)
        self.runner.start(lambda:(None,inspect_photo(source,cut,area)))

    def ready(self,payload):
        name,(self.base,self.trials)=payload
        self.available=True
        self.actions.setEnabled(True)
        if name:
            self.is_demo = name == "合成示例"
            self.name=name
            self.full=self.base.image
            self.cut.setValue(self.base.threshold)
            self.area.setValue(self.base.minimum)
            self.excluded=[]
            self.scale.setValue(0)
        self.excluded=[]
        self.result=self.base
        self.update_view()

    def select(self,rect):
        x,y,w,h=rect
        if w>=24 and h>=24:
            self.run(self.result.image[y:y+h,x:x+w].copy())
        elif max(w,h)<12:
            idx=int(self.base.labels[y,x])
            if idx and idx not in self.excluded:
                self.excluded.append(idx)
                self.update_view()

    def undo(self):
        if self.excluded:
            self.excluded.pop()
            self.update_view()

    def pin(self):
        if self.result:
            s=self.result
            self.reference=(*s.summary()[:2],s.threshold,s.minimum,self.scale.value(),s.image.shape[1::-1],self.is_demo)
            self.update_view()

    def update_view(self,*_):
        if not self.base:
            return
        s=self.result=self.base.without(self.excluded)
        self.preview.display(s.overlay(self.ids.isChecked()))
        n,cov,qs,cv,cells=s.summary(self.scale.value())
        unit='mm' if self.scale.value() else 'px'
        ds=' / '.join(f'{q:.3f}' for q in qs)+' '+unit if qs else '无'
        fmt=lambda c:'—' if c is None else f'{c:.2f}%'
        self.status.setText(f'{self.name}   {s.image.shape[1]} × {s.image.shape[0]} px   已用亮度差 {s.threshold}，最小面积 {s.minimum} px²，排除 {len(self.excluded)} 处')
        self.metrics.setText(f'候选 {n} 处    投影覆盖 {cov:.2f}%    等效直径 P10 / P50 / P90   {ds}')
        self.grid.setText('九格覆盖率（逐行）  '+'   |   '.join('  '.join(map(fmt,cells[i:i+3])) for i in (0,3,6))+f'    格间 CV {fmt(cv)}')
        self.report=describe(s,self.trials,self.scale.value(),self.reference,self.is_demo,len(self.excluded))
        self.compare.setText(self.report.split('\n\n')[-2] if self.reference else
                             f'密度 {10000*n/s.leaf.sum():.2f} 处/万叶区像素。已自动分析阈值敏感性和分布差异，点“查看完整分析”。')

    def failed(self,error):
        self.status.setText('分析失败，请重新选图。'+error)
        self.base=self.result=self.full=None
        self.report=''
        self.preview.clear()
        self.preview.original=None
        self.metrics.clear()
        self.grid.clear()
        self.compare.clear()

    def show_report(self):
        from PySide6.QtWidgets import QDialog, QTextBrowser
        dialog=QDialog(self)
        dialog.setWindowTitle('叶面雾滴分析 · 本地报告')
        dialog.resize(750,630)
        view=QTextBrowser()
        view.setPlainText(self.report)
        QVBoxLayout(dialog).addWidget(view)
        dialog.exec()

    def save_report(self):
        save_with_dialog(self,'保存图文报告','雾滴分析.html','HTML (*.html)',
                         lambda p:p.write_text(report_html(self.result,self.report),encoding='utf8'))

    def png(self):
        if self.result:
            save_with_dialog(self,'保存候选图','雾滴标注.png','PNG (*.png)',
                             lambda p:cv2.imencode('.png',self.result.overlay(self.ids.isChecked()))[1].tofile(p))

    def csv(self):
        if self.result:
            save_with_dialog(self,'导出统计','雾滴统计.csv','CSV (*.csv)',
                             lambda p:self.result.export(p,self.scale.value()))
