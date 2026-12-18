"""Entry point and CLI. Port of cli.rs / main.rs, plus headless subcommands."""

from __future__ import annotations

import argparse
import logging
import sys


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="handy", description="Offline speech-to-text (Python port of Handy).")
    p.add_argument("--toggle-transcription", action="store_true", help="Toggle recording; starts Handy if needed")
    p.add_argument("--toggle-post-process", action="store_true", help="Toggle recording with post-processing")
    p.add_argument("--cancel", action="store_true", help="Cancel the current operation on a running instance")
    p.add_argument("--start-hidden", action="store_true", help="Launch without showing the window")
    p.add_argument("--no-tray", action="store_true", help="Launch without the system tray icon")
    p.add_argument("--show", action="store_true", help="Bring the running instance's window to front")
    p.add_argument("--debug", action="store_true", help="Verbose logging")
    sub = p.add_subparsers(dest="cmd")
    t = sub.add_parser("transcribe", help="Transcribe audio files and print the text (no GUI)")
    t.add_argument("files", nargs="+")
    t.add_argument("--model", help="Model id (default: the selected model)")
    t.add_argument("--language", help="Language code or 'auto'")
    t.add_argument("--post-process", action="store_true")
    m = sub.add_parser("models", help="List or download models")
    m.add_argument("action", choices=["list", "download", "delete", "select"])
    m.add_argument("model", nargs="?")
    return p


def _headless(args) -> int:
    import dataclasses

    from . import models
    from .settings import SettingsStore

    store = SettingsStore()
    if args.cmd == "models":
        if args.action == "list":
            sel = store.get().selected_model
            for mi in models.CATALOG:
                flag = "*" if mi.id == sel else (" " if not models.is_downloaded(mi.id) else "+")
                print(f"{flag} {mi.id:18} {mi.size_mb:5d} MB  {mi.name}")
            print("\n* selected  + downloaded")
            return 0
        if not args.model or models.get_model(args.model) is None:
            print("Unknown model; see `handy models list`", file=sys.stderr)
            return 2
        if args.action == "download":
            last = [-1]

            def prog(d, t):
                pct = int(100 * d / t) if t else 0
                if pct != last[0]:
                    last[0] = pct
                    print(f"\r{args.model}: {pct}%", end="", flush=True)

            models.ModelDownloader().download(args.model, prog)
            print()
            if not store.get().selected_model:
                store.update(selected_model=args.model)
        elif args.action == "delete":
            models.delete_model(args.model)
        elif args.action == "select":
            store.update(selected_model=args.model)
        return 0

    from .history import HistoryManager
    from .coordinator import Coordinator
    from .transcription import TranscriptionManager

    s = store.get()
    overrides = {}
    if args.model:
        overrides["selected_model"] = args.model
    if args.language:
        overrides["selected_language"] = args.language
    if overrides:
        store.get = (lambda base=dataclasses.replace(s, **overrides): dataclasses.replace(base))  # type: ignore[method-assign]
    coord = Coordinator(store, TranscriptionManager(), HistoryManager())
    for f in args.files:
        print(coord.transcribe_file(f, post_process=args.post_process))
    return 0


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    logging.basicConfig(level=logging.DEBUG if args.debug else logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    if args.cmd:
        return _headless(args)
    from .ui.app import run_gui

    return run_gui(args)


if __name__ == "__main__":
    sys.exit(main())
