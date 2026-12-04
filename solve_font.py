#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""用位图最近邻解番茄小说的字体混淆。

番茄的 @font-face 字体是 Source Han Sans SC Normal 的子集，但汉字轮廓被做了
微小的坐标扰动，所以精确轮廓哈希匹配不上。改成：把目标字体的每个 PUA 字形和
源字体里所有候选字都渲染成小位图，用汉明距离找最近邻。
"""
import json
import sys

import numpy as np
from PIL import Image, ImageDraw, ImageFont

SIZE = 64          # 渲染尺寸
BITS = 48          # 二值化后参与比较的边长


def render(font, cp, size=SIZE):
    """把单个码位渲染成灰度位图。"""
    img = Image.new("L", (size, size), 255)
    d = ImageDraw.Draw(img)
    try:
        d.text((size // 2, size // 2), chr(cp), font=font, fill=0, anchor="mm")
    except Exception:
        return None
    a = np.asarray(img, dtype=np.uint8)
    return a


def to_bits(arr, bits=BITS):
    """灰度图 -> 二值位图 -> 打包成 uint64 数组。"""
    img = Image.fromarray(arr).resize((bits, bits), Image.BILINEAR)
    b = (np.asarray(img) < 160).astype(np.uint8).ravel()
    return np.packbits(b)


def source_codepoints():
    """源字体里需要比对的候选字：常用汉字 + 常用标点/符号。"""
    cps = list(range(0x4E00, 0xA000))      # CJK 统一表意文字
    cps += list(range(0x3400, 0x4E00))     # 扩展 A
    cps += list(range(0x3000, 0x3040))     # CJK 标点
    cps += list(range(0xFF00, 0xFF61))     # 全角
    cps += list(range(0x20, 0x7F))         # ASCII
    return cps


def main(font_path, source_path, out_path):
    tgt = ImageFont.truetype(font_path, SIZE)
    src = ImageFont.truetype(source_path, SIZE)

    from fontTools.ttLib import TTFont
    tcmap = TTFont(font_path).getBestCmap()
    pua = sorted(c for c in tcmap if 0xE000 <= c <= 0xF8FF)
    print(f"目标字体 {len(pua)} 个 PUA 码位", flush=True)

    tbits, tkeep = [], []
    for cp in pua:
        a = render(tgt, cp)
        if a is not None:
            tbits.append(to_bits(a))
            tkeep.append(cp)
    tbits = np.stack(tbits)
    print("目标位图完成:", tbits.shape, flush=True)

    cps = source_codepoints()
    sbits, skeep = [], []
    for i, cp in enumerate(cps):
        if i % 5000 == 0:
            print(f"  源字体渲染 {i}/{len(cps)}", flush=True)
        a = render(src, cp)
        if a is None:
            continue
        if (np.asarray(a) < 160).sum() < 3:   # 空格/缺字跳过
            continue
        sbits.append(to_bits(a))
        skeep.append(cp)
    sbits = np.stack(sbits)
    print("源位图完成:", sbits.shape, flush=True)

    # 汉明距离：把位图展成 bit 矩阵，用矩阵乘法算 XOR 的 popcount
    def unpack(m):
        return np.unpackbits(m, axis=1).astype(np.float32)

    T = unpack(tbits)                      # (n_t, BITS*BITS)
    S = unpack(sbits)                      # (n_s, BITS*BITS)
    Tn = T.sum(1)
    Sn = S.sum(1)

    mapping, scores = {}, {}
    step = 400
    for i in range(0, len(T), step):
        chunk = T[i:i + step]
        inter = chunk @ S.T                            # 共同黑点
        union = Tn[i:i + step, None] + Sn[None, :] - inter
        iou = inter / np.maximum(union, 1)
        best = iou.argmax(1)
        bestv = iou[np.arange(len(best)), best]
        for k, (j, v) in enumerate(zip(best, bestv)):
            cp = tkeep[i + k]
            mapping[cp] = chr(skeep[j])
            scores[cp] = float(v)
        print(f"  {i + len(chunk)}/{len(T)} 完成", flush=True)

    vals = np.array(list(scores.values()))
    print(f"\nIoU 分布: min={vals.min():.3f} 中位={np.median(vals):.3f} max={vals.max():.3f}")
    low = [(hex(c), mapping[c], round(scores[c], 3)) for c in mapping if scores[c] < 0.6]
    print(f"低置信度 {len(low)} 个: {low[:20]}")

    json.dump({"map": {hex(k): v for k, v in sorted(mapping.items())},
               "iou": {hex(k): round(v, 4) for k, v in sorted(scores.items())}},
              open(out_path, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("已写出", out_path)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2], sys.argv[3])
