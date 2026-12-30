"""Compare two offline portal snapshots without printing any ticket data.

python -m deploy.compare_feedback latest.sqlite3 restored.sqlite3
Exit 0 for equal feedback, 1 for differences, 2 for invalid inputs.
"""
import argparse
from contextlib import closing
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import sqlite3


@dataclass
class Counts:
    equal: int = 0
    missing_in_candidate: int = 0
    only_in_candidate: int = 0
    changed: int = 0

    @property
    def different(self) -> bool:
        return bool(self.missing_in_candidate or self.only_in_candidate or self.changed)


def _rows(database: Path):
    if database.is_symlink() or not database.is_file():
        raise ValueError("A regular offline snapshot is required.")
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("BEGIN")
        if db.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
            raise ValueError("Invalid database.")
        columns = {row[1] for row in db.execute("PRAGMA table_info(feedback)")}
        # Both columns were absent on the standalone site. Only their migration
        # defaults are equivalent to a missing field.
        memo = "memo" if "memo" in columns else "''"
        account = "user_id" if "user_id" in columns else "NULL"
        result = db.execute(f"""
            SELECT id, request_id, payload_hash, token_hash, kind, message, contact, platform,
                   app_version, os_version, status, reply, created_at, updated_at, {memo}, {account}
            FROM feedback ORDER BY id COLLATE BINARY
        """)
        previous = None
        for row in result:
            if not isinstance(row[0], str) or not row[0] or row[0] == previous:
                raise ValueError("Invalid feedback identifier.")
            previous = row[0]
            yield row


def compare_feedback(latest: Path, candidate: Path) -> Counts:
    if latest.samefile(candidate):
        raise ValueError("Two distinct snapshots are required.")
    counts = Counts()
    with closing(_rows(latest)) as current, closing(_rows(candidate)) as restored:
        left, right = next(current, None), next(restored, None)
        while left is not None or right is not None:
            if right is None or (left is not None and left[0] < right[0]):
                counts.missing_in_candidate += 1
                left = next(current, None)
            elif left is None or right[0] < left[0]:
                counts.only_in_candidate += 1
                right = next(restored, None)
            else:
                if left == right:
                    counts.equal += 1
                else:
                    counts.changed += 1
                left, right = next(current, None), next(restored, None)
    return counts


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="对照两份离线快照中的反馈记录，仅输出计数。")
    parser.add_argument("latest", type=Path, help="最新可信快照")
    parser.add_argument("candidate", type=Path, help="准备恢复的候选快照")
    args = parser.parse_args(argv)
    try:
        counts = compare_feedback(args.latest, args.candidate)
    except (OSError, ValueError, sqlite3.Error):
        print("无法核对两份独立的反馈快照。请检查文件、表结构和完整性。")
        return 2
    print(json.dumps(asdict(counts), sort_keys=True))
    return int(counts.different)


if __name__ == "__main__":
    raise SystemExit(main())
