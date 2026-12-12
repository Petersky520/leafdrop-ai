import csv
import math
import numpy as np
import cv2
import pytest
from core.spray import scan, demo


def test_six_and_review(tmp_path):
    result = scan(demo())
    n, coverage, qs, cv, cells = result.summary()
    assert n == 6 and 3.4 < coverage < 3.8
    assert len(cells) == 9 and cv > 0 and qs == sorted(qs)
    filtered = result.without([1, 5])
    assert filtered.summary()[0] == 4 and filtered.summary()[1] < coverage
    assert set(np.unique(filtered.labels)) == set(range(5))
    assert result.summary(10)[2] == pytest.approx(np.array(qs)/10)
    assert filtered.overlay().shape == result.image.shape
    dest = tmp_path / '雾滴.csv'
    filtered.export(dest, 10)
    rows = list(csv.reader(dest.read_text(encoding='utf-8-sig').splitlines()))
    assert len(rows) == 8 and float(rows[-1][-1]) == pytest.approx(filtered.drops[-1][3]/10)
    assert result.without(range(1,7)).summary()[:4] == (0,0,[],None)


def test_green_blank_and_single_disk():
    image = np.full((180,180,3), (30,120,50), np.uint8)
    assert scan(image).summary()[:4] == (0,0,[],None)
    cv2.circle(image,(90,90),9,(240,240,240),-1)
    s = scan(image)
    assert s.leaf.all() and len(s.drops)==1
    assert s.drops[0][3] == pytest.approx(18, abs=.5)
    assert s.summary()[1] == pytest.approx(100*253/180**2)
    assert scan(image,minimum=254).summary()[0]==0


def test_no_green_and_scale_limits():
    with pytest.raises(ValueError):
        scan(np.zeros((120,120,3),np.uint8))
    with pytest.raises(ValueError):
        scan(demo()[:8])
    assert scan(cv2.resize(demo(),(1800,1080))).image.shape[1]==1280
