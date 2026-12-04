from pathlib import Path
import re
import sqlite3

base = Path("data/src/main/sqldelight/tachiyomi")
with sqlite3.connect(":memory:") as db:
    db.execute("PRAGMA foreign_keys = ON")
    for table in ("manga", "chapter", "history"):
        sq = (base / "data" / f"{table}.sq").read_text()
        create = re.search(rf"(?ms)^CREATE TABLE {table}\(.*?^\);", sq).group()
        db.execute(re.sub(r" AS (?:List<String>|Boolean|Instant|UpdateStrategy|JsonObject|Int)", "", create))
    db.executescript((base / "migrations/20.sqm").read_text())
    db.execute("INSERT INTO history_sync_meta(slot,device_id,active_account) VALUES(1,'device','account')")
    db.execute("INSERT INTO history_sync_library_meta(account_key) VALUES('account')")
    db.execute("""INSERT INTO manga(id,source_id,remote_url,remote_title,remote_status,remote_update_strategy,
        remote_memo,user_favorite_at,user_notes,user_reader_flags,user_chapter_flags,
        state_chapter_fetch_interval,state_initialized)
        VALUES(1,2,'/manga/1','Fictional title',0,0,'{}',50,'',0,0,0,1)""")
    db.execute("UPDATE manga SET user_favorite_at=NULL WHERE id=1")
    db.execute("INSERT INTO history_sync_library_guard(slot,applying) VALUES(1,1)")
    db.execute("UPDATE manga SET user_favorite_at=100 WHERE id=1")
    db.execute("UPDATE history_sync_library_guard SET applying=0 WHERE slot=1")
    db.execute("UPDATE manga SET source_id=3, remote_url='/manga/new' WHERE id=1")
    events = db.execute("""SELECT source_id,manga_url,included,date_added
        FROM history_sync_library_outbox ORDER BY event_clock""").fetchall()
    assert events == [(2,'/manga/1',1,50),(2,'/manga/1',0,50),
        (2,'/manga/1',0,100),(3,'/manga/new',1,100)], events

    db.execute("""INSERT INTO chapter(id,manga_id,remote_url,remote_name,remote_chapter_number,
        remote_order,remote_memo,user_read,user_bookmark,user_last_page_read,state_date_fetch)
        VALUES(1,1,'/chapter/1','Chapter 1',1,0,'{}',0,1,3,110)""")
    db.execute("INSERT INTO history(id,manga_id,chapter_id,read_at,read_duration) VALUES(1,1,1,120,30)")
    queries = (base / "data" / "historySync.sq").read_text()
    sql = lambda name: re.search(rf"(?ms)^{name}:\n(.*?;)", queries).group(1)
    db.execute(sql("applyChapter"),{"read":1,"lastPageRead":8,"chapterId":1})
    db.execute(sql("applyHistory"),{"lastRead":240,"chapterId":1})
    assert db.execute("SELECT user_read,user_bookmark,user_last_page_read FROM chapter").fetchone() == (1,1,8)
    assert db.execute("SELECT read_at,read_duration FROM history").fetchone() == (240,30)
    assert db.execute(sql("getLocalChapters")).fetchone()[7:] == (1,8,240)
    print("SQLite passed: migration, favorites add/remove, source change, no echo, progress, bookmarks, duration.")
