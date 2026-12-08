#!/usr/bin/env python3
"""저장소 루트의 icon-512.png(니어4050 로고)로 안드로이드 런처 아이콘을 만든다.

  python3 tools/make_icons.py

만드는 것
  res/mipmap-*/ic_launcher.png             일반 런처 아이콘 (48~192)
  res/mipmap-*/ic_launcher_round.png       둥근 아이콘
  res/mipmap-*/ic_launcher_foreground.png  적응형(adaptive) 아이콘 앞면 — 배지 부분만
  res/mipmap-anydpi-v26/ic_launcher.xml    적응형 아이콘 정의 (배경 = @color/ic_launcher_background)
"""
import os
from PIL import Image
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
ANDROID = os.path.dirname(HERE)
REPO = os.path.dirname(ANDROID)
SRC = os.path.join(REPO, 'icon-512.png')

LEGACY = {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}
ADAPTIVE = {'mdpi': 108, 'hdpi': 162, 'xhdpi': 216, 'xxhdpi': 324, 'xxxhdpi': 432}


def badge_layer(src):
    """아이콘에서 배지(니어4050 로고)만 잘라 투명 배경 레이어로 만든다."""
    a = np.array(src.convert('RGB')).astype(int)
    r, g, b = a[:, :, 0], a[:, :, 1], a[:, :, 2]
    # 배경은 초록 계열: G 가 R·B 보다 확실히 큰 픽셀을 배경으로 본다
    art = ~((g > r + 18) & (g > b + 10))
    h, w = art.shape
    m = 40  # 아이콘 테두리(금색 프레임)는 제외
    art[:m, :] = False
    art[-m:, :] = False
    art[:, :m] = False
    art[:, -m:] = False
    ys, xs = np.where(art)
    box = (int(xs.min()), int(ys.min()), int(xs.max()) + 1, int(ys.max()) + 1)
    crop = src.convert('RGBA').crop(box)
    alpha = Image.fromarray((art[box[1]:box[3], box[0]:box[2]] * 255).astype('uint8'))
    # 가장자리가 딱딱하지 않도록 알파를 살짝 번지게 한다
    from PIL import ImageFilter
    alpha = alpha.filter(ImageFilter.GaussianBlur(1.2))
    crop.putalpha(alpha)
    return crop


def main():
    src = Image.open(SRC).convert('RGB')
    layer = badge_layer(src)

    for density, size in LEGACY.items():
        d = os.path.join(ANDROID, 'res', 'mipmap-' + density)
        os.makedirs(d, exist_ok=True)
        icon = src.resize((size, size), Image.LANCZOS)
        icon.save(os.path.join(d, 'ic_launcher.png'))
        icon.save(os.path.join(d, 'ic_launcher_round.png'))

    for density, size in ADAPTIVE.items():
        d = os.path.join(ANDROID, 'res', 'mipmap-' + density)
        os.makedirs(d, exist_ok=True)
        canvas = Image.new('RGBA', (size, size), (0, 0, 0, 0))
        # 안전 영역(가운데 원) 안에 들어오도록 배지 폭을 캔버스의 약 56% 로
        target_w = int(size * 0.56)
        ratio = target_w / layer.width
        art = layer.resize((target_w, max(1, int(layer.height * ratio))), Image.LANCZOS)
        canvas.alpha_composite(art, ((size - art.width) // 2, (size - art.height) // 2))
        canvas.save(os.path.join(d, 'ic_launcher_foreground.png'))

    anydpi = os.path.join(ANDROID, 'res', 'mipmap-anydpi-v26')
    os.makedirs(anydpi, exist_ok=True)
    xml = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@color/ic_launcher_background" />\n'
        '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n'
        '</adaptive-icon>\n'
    )
    for name in ('ic_launcher.xml', 'ic_launcher_round.xml'):
        with open(os.path.join(anydpi, name), 'w', encoding='utf-8') as f:
            f.write(xml)

    print('아이콘 생성 완료')


if __name__ == '__main__':
    main()
