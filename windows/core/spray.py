"""Projected bright regions on green foliage. No contact angle or volume inference."""
import csv
import math
from dataclasses import dataclass
import cv2
import numpy as np


@dataclass
class Spray:
    image: np.ndarray
    leaf: np.ndarray
    labels: np.ndarray
    drops: list
    threshold: int
    minimum: int

    def without(self, indices):
        if not indices:
            return self
        keep = [i for i in range(1,len(self.drops)+1) if i not in indices]
        ids = np.zeros(len(self.drops)+1,np.int32)
        ids[keep] = np.arange(1,len(keep)+1)
        return Spray(self.image,self.leaf,ids[self.labels],[self.drops[i-1] for i in keep],
                     self.threshold,self.minimum)

    def summary(self, scale=0):
        area = int(self.leaf.sum())
        mask = self.labels > 0
        diam = sorted(d[3] / (scale or 1) for d in self.drops)
        cells = []
        h, w = mask.shape
        for j in range(3):
            for i in range(3):
                sl = np.s_[j*h//3:(j+1)*h//3, i*w//3:(i+1)*w//3]
                n = int(self.leaf[sl].sum())
                cells.append(100 * mask[sl].sum() / n if n >= h*w/90 else None)
        valid = [c for c in cells if c is not None]
        cv = 100*np.std(valid)/np.mean(valid) if len(valid) >= 2 and sum(valid) else None
        quantiles = [diam[round((len(diam)-1)*q/10)] for q in (1,5,9)] if diam else []
        return len(diam), 100*mask.sum()/area, quantiles, cv, cells

    def overlay(self, numbers=True):
        out = self.image.copy()
        out[~self.leaf] //= 3
        edge = cv2.morphologyEx((self.labels > 0).astype('uint8'), cv2.MORPH_GRADIENT,
                                np.ones((3,3), np.uint8))
        out[edge > 0] = (0, 210, 255)
        if numbers:
            for i, (_, x, y, _) in enumerate(self.drops, 1):
                pos = (max(0, min(out.shape[1]-22, round(x)-4)), max(10,round(y)))
                for color, thick in [((0,0,0), 3), ((255,255,255), 1)]:
                    cv2.putText(out, str(i), pos, cv2.FONT_HERSHEY_SIMPLEX, .33, color, thick, cv2.LINE_AA)
        return out

    def export(self, path, scale=0):
        count, cov, qs, cv, cells = self.summary(scale)
        with open(path, 'w', encoding='utf-8-sig', newline='') as f:
            row = csv.writer(f).writerow
            row(['分析宽px','分析高px','亮度阈值','最小面积px²','叶区px²','候选数','投影覆盖率%','格间CV%','分析px/mm'])
            row([self.image.shape[1], self.image.shape[0], self.threshold,self.minimum,int(self.leaf.sum()),count,cov,cv,scale or None])
            row(['九格覆盖率%（行优先，空白为无效格）', *cells])
            row(['编号','面积px²','中心X','中心Y','投影等效直径px','投影等效直径mm'])
            for i,(area,x,y,d) in enumerate(self.drops,1):
                row([i,area,x,y,d,d/scale if scale else None])


def scan(image, threshold=26, minimum=20):
    h,w = image.shape[:2]
    if min(h,w)<24:
        raise ValueError('图像过小，请换用清晰的叶片照片。')
    if max(h,w)>1280:
        factor = 1280/max(h,w)
        image = cv2.resize(image,(max(1,round(w*factor)),max(1,round(h*factor))),interpolation=cv2.INTER_AREA)
    h,w = image.shape[:2]
    if min(h,w)<24 or not 1 <= threshold <= 100 or not 1 <= minimum <= h*w:
        raise ValueError('请检查图片尺寸和检测参数。')
    b,g,r = cv2.split(image.astype(np.int16))
    green = ((g>=40)&(g-r>=6)&(g-b>=12)).astype('uint8')
    _, regions, stats, _ = cv2.connectedComponentsWithStats(green)
    if len(stats)<2 or max(stats[1:,4]) < h*w*.03:
        raise ValueError('未找到足够大的绿色叶区，请裁出单片绿叶并改善光照。')
    leaf = regions == (1+np.argmax(stats[1:,4]))
    # Fill isolated bright holes, retaining the exterior as background.
    outside = np.pad((~leaf).astype('uint8'),1,constant_values=1)
    cv2.floodFill(outside,None,(0,0),2)
    leaf = outside[1:-1,1:-1]!=2
    y = ((r*3+g*6+b)//10).astype('float32')
    radius = max(9, max(h,w)//28)
    k = (radius*2+1,)*2
    mean = cv2.boxFilter(y*leaf,-1,k,normalize=False,borderType=cv2.BORDER_CONSTANT)
    mean /= np.maximum(1,cv2.boxFilter(leaf.astype('float32'),-1,k,normalize=False,borderType=cv2.BORDER_CONSTANT))
    bright = ((y>=mean+threshold)&leaf).astype('uint8')
    gaps = np.pad(1-bright,1,constant_values=1)
    cv2.floodFill(gaps,None,(0,0),2)
    bright = ((gaps[1:-1,1:-1]!=2)&leaf).astype('uint8')
    _, raw, stats, centers = cv2.connectedComponentsWithStats(bright)
    lookup = np.zeros(len(stats),np.int32)
    drops = []
    for idx,(left,top,dx,dy,n) in enumerate(stats[1:],1):
        if not minimum<=n<=h*w*.035 or min(dx,dy)<3 or max(dx,dy)>2.7*min(dx,dy):
            continue
        if n<.38*dx*dy or left==0 or top==0 or left+dx==w or top+dy==h:
            continue
        x,cy = centers[idx]
        drops.append((int(n),float(x),float(cy),math.sqrt(4*n/math.pi)))
        lookup[idx]=len(drops)
    return Spray(image,leaf,lookup[raw],drops,threshold,minimum)


def demo():
    img=np.full((360,600,3),(20,25,30),np.uint8)
    cv2.ellipse(img,(300,180),(280,158),0,0,360,(43,135,62),-1)
    for x,y,r in [(120,150,13),(200,105,17),(280,200,22),(395,228,18),(476,144,14),(204,252,12)]:
        cv2.circle(img,(x,y),r,(162,235,178),-1)
    return img
