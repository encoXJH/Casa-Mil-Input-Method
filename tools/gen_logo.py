from argparse import ArgumentParser
from pathlib import Path

from PIL import Image, ImageOps


RES = Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "res"
LEGACY_SIZES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}


def write_icon(artwork, destination, canvas_size, artwork_size):
    scaled = ImageOps.contain(artwork, (artwork_size, artwork_size), Image.Resampling.LANCZOS)
    icon = Image.new("RGBA", (canvas_size, canvas_size))
    icon.paste(scaled, ((canvas_size - scaled.width) // 2, (canvas_size - scaled.height) // 2))
    icon.save(RES / destination, optimize=True)


def main():
    parser = ArgumentParser(description="Generate Android app icons from a source image.")
    parser.add_argument("source", type=Path)
    args = parser.parse_args()
    with Image.open(args.source) as source:
        artwork = source.convert("RGBA")

    write_icon(artwork, "drawable/app_logo.png", 512, 512)
    # Reserve padding around the artwork for the launcher's adaptive mask.
    write_icon(artwork, "drawable/ic_launcher_foreground.png", 432, 256)
    for density, size in LEGACY_SIZES.items():
        write_icon(artwork, f"mipmap-{density}/ic_launcher.png", size, size)


if __name__ == "__main__":
    main()
