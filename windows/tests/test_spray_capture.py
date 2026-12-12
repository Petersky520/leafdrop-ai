from core.spray import demo
from ui.tab_vision import _photo


def test_single_capture_routes_green_leaf_only():
    img = demo()
    result = _photo(img, 'USB', {}, ('auto',26,20))
    assert result.measurement is None
    assert len(result.spray[0].drops) == 6
    assert _photo(img, 'USB', {}, ('angle',26,20)).spray is None
    grey = img[:, :, [1,1,1]]
    assert _photo(grey, 'album', {}, ('auto',26,20)).spray is None
