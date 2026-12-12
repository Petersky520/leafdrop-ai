"""Draw the LeafDrop AI icon and export the Windows icon sizes."""

from pathlib import Path

from PIL import Image, ImageDraw


ICON_SIZES = (16, 32, 48, 64, 128, 256)
DEFAULT_ICON = Path(__file__).resolve().parent / "assets" / "leafdrop.ico"


def _curve(start, *segments):
    """Sample connected cubic Bézier segments for Pillow's drawing methods."""
    points = [start]
    for control1, control2, end in segments:
        for step in range(1, 33):
            t = step / 32
            u = 1 - t
            points.append(tuple(
                round(u**3 * a + 3 * u**2 * t * b + 3 * u * t**2 * c + t**3 * d)
                for a, b, c, d in zip(start, control1, control2, end)
            ))
        start = end
    return points


def generate_icon(output_path: Path | str) -> Path:
    """Write a transparent, six-resolution LeafDrop AI icon and return its path."""
    icon = Image.new("RGBA", (512, 512))
    draw = ImageDraw.Draw(icon)
    draw.rounded_rectangle((12, 12, 499, 499), radius=108, fill="#0F766E")

    leaf = _curve(
        (91, 392),
        ((130, 321), (175, 300), (254, 326)),
        ((319, 347), (367, 314), (418, 283)),
        ((394, 367), (327, 407), (241, 403)),
        ((177, 400), (136, 375), (91, 392)),
    )
    draw.polygon(leaf, fill="#A7F36B")
    vein = _curve((137, 375), ((212, 343), (281, 407), (375, 325)))
    draw.line(vein, width=9, fill="#43AD77", joint="curve")

    droplet = _curve(
        (256, 72),
        ((283, 113), (353, 179), (353, 234)),
        ((353, 290), (313, 328), (256, 328)),
        ((199, 328), (159, 290), (159, 234)),
        ((159, 179), (229, 113), (256, 72)),
    )
    draw.polygon(droplet, fill="#55DDE0", outline="#D7FDF3", width=12)
    highlight = _curve((227, 165), ((203, 194), (192, 215), (195, 240)))
    draw.line(highlight, width=13, fill="#ECFFFA", joint="curve")
    draw.ellipse((189, 233, 201, 245), fill="#ECFFFA")

    draw.rounded_rectangle((81, 418, 431, 433), radius=7, fill="#6DEDF0")
    draw.line(((179, 425), (126, 345)), width=15, fill="#FFAC57")
    draw.ellipse((116, 336, 134, 354), fill="#FFAC57")
    draw.ellipse((167, 413, 191, 437), fill="#FFAC57")

    output = Path(output_path)
    output.parent.mkdir(parents=True, exist_ok=True)
    icon.resize((256, 256), Image.Resampling.LANCZOS).save(
        output, format="ICO", sizes=[(size, size) for size in ICON_SIZES],
    )
    return output


if __name__ == "__main__":
    print(generate_icon(DEFAULT_ICON))
