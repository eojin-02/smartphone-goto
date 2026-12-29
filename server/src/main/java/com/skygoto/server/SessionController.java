package com.skygoto.server;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.springframework.http.HttpStatus.ACCEPTED;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@RestController
@RequestMapping("/sessions")
class SessionController {

    private final JdbcClient db;
    private final Storage storage;

    SessionController(JdbcClient db, Storage storage) {
        this.db = db;
        this.storage = storage;
    }

    record NewSession(String id, String target, Double ra, Double dec, Integer framesExpected, String device) {}

    /** 세션 생성. 같은 id 로 다시 와도 받아준다(앱 업로드 재시도). */
    @PostMapping
    ResponseEntity<Map<String, String>> create(@RequestBody NewSession s) {
        if (s.id() == null || !s.id().matches("[A-Za-z0-9_.-]{1,64}")) {
            throw new ResponseStatusException(BAD_REQUEST, "id must match [A-Za-z0-9_.-]{1,64}");
        }
        db.sql("""
                        insert into sessions (id, target, ra_deg, dec_deg, frames_expected, device, started_at)
                        values (?, ?, ?, ?, ?, ?, ?)
                        on conflict (id) do nothing
                        """)
                .params(s.id(), s.target(), s.ra(), s.dec(), s.framesExpected(), s.device(), OffsetDateTime.now())
                .update();
        return ResponseEntity.status(CREATED).body(Map.of("id", s.id()));
    }

    @GetMapping("/{id}")
    Map<String, Object> get(@PathVariable String id) {
        return db.sql("select * from sessions where id = ?").param(id).query().singleRow();
    }

    // --- 프레임 / 가중치 맵 업로드: SHA-256 헤더로 멱등 ---

    @PutMapping(path = "/{id}/frames/{n}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    ResponseEntity<Map<String, Object>> putFrame(
            @PathVariable String id, @PathVariable int n,
            @RequestHeader(value = "X-SHA256", required = false) String expected,
            @RequestBody byte[] body) {
        return store(id, n, body, expected, true, "frame_%04d.dng".formatted(n));
    }

    @PutMapping(path = "/{id}/frames/{n}/weightmap", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    ResponseEntity<Map<String, Object>> putWeightMap(
            @PathVariable String id, @PathVariable int n,
            @RequestHeader(value = "X-SHA256", required = false) String expected,
            @RequestBody byte[] body) {
        return store(id, n, body, expected, false, "weight_%04d.npy".formatted(n));
    }

    private ResponseEntity<Map<String, Object>> store(String id, int n, byte[] body, String expected,
                                                      boolean isFrame, String name) {
        requireSession(id);
        String sha = Storage.sha256(body);
        if (expected != null && !expected.equalsIgnoreCase(sha)) {
            throw new ResponseStatusException(BAD_REQUEST, "sha256 mismatch: got " + sha);
        }
        String table = isFrame ? "frames" : "weight_maps";
        String existing = db.sql("select sha256 from " + table + " where session_id = ? and n = ?")
                .params(id, n).query(String.class).optional().orElse(null);
        if (sha.equals(existing)) {
            return ResponseEntity.ok(Map.of("sha256", sha, "duplicate", true)); // 같은 바이트, 다시 쓰지 않는다
        }

        String path = storage.put(id, name, body, false).toString().replace('\\', '/');
        if (isFrame) {
            db.sql("""
                    insert into frames (session_id, n, path, sha256, bytes) values (?, ?, ?, ?, ?)
                    on conflict (session_id, n) do update
                      set path = excluded.path, sha256 = excluded.sha256, bytes = excluded.bytes
                    """).params(id, n, path, sha, (long) body.length).update();
        } else {
            db.sql("""
                    insert into weight_maps (session_id, n, path, sha256) values (?, ?, ?, ?)
                    on conflict (session_id, n) do update
                      set path = excluded.path, sha256 = excluded.sha256
                    """).params(id, n, path, sha).update();
        }
        return ResponseEntity.status(CREATED).body(Map.of("sha256", sha, "duplicate", false));
    }

    @GetMapping("/{id}/frames")
    List<Map<String, Object>> frames(@PathVariable String id) {
        return db.sql("""
                select f.n, f.path, f.sha256, w.path as weight_path
                from frames f
                left join weight_maps w on w.session_id = f.session_id and w.n = f.n
                where f.session_id = ?
                order by f.n
                """).param(id).query().listOfRows();
    }

    @GetMapping("/{id}/frames/{n}")
    ResponseEntity<byte[]> frame(@PathVariable String id, @PathVariable int n) {
        return file(db.sql("select path from frames where session_id = ? and n = ?")
                .params(id, n).query(String.class).optional().orElseThrow(SessionController::notFound));
    }

    @GetMapping("/{id}/frames/{n}/weightmap")
    ResponseEntity<byte[]> weightMap(@PathVariable String id, @PathVariable int n) {
        return file(db.sql("select path from weight_maps where session_id = ? and n = ?")
                .params(id, n).query(String.class).optional().orElseThrow(SessionController::notFound));
    }

    // --- 세션 로그 (JSONL, 이어붙이기) ---

    @PutMapping(path = "/{id}/log", consumes = {MediaType.TEXT_PLAIN_VALUE, "application/x-ndjson"})
    Map<String, Object> appendLog(@PathVariable String id, @RequestBody byte[] jsonl) {
        requireSession(id);
        String path = storage.put(id, "session.jsonl", jsonl, true).toString().replace('\\', '/');
        db.sql("update sessions set started_at = coalesce(started_at, now()) where id = ?").param(id).update();
        return Map.of("bytes", jsonl.length, "path", path);
    }

    @GetMapping(path = "/{id}/log", produces = "application/x-ndjson")
    ResponseEntity<byte[]> log(@PathVariable String id) {
        requireSession(id);
        try {
            return file(id + "/session.jsonl");
        } catch (java.io.UncheckedIOException ex) {
            // A new session has no log until the first PUT.
            if (ex.getCause() instanceof java.nio.file.NoSuchFileException) {
                throw notFound();
            }
            throw ex;
        }
    }

    // --- 합성 작업 / 결과 ---

    @PostMapping("/{id}/stack")
    ResponseEntity<Map<String, Object>> stack(@PathVariable String id,
                                              @RequestParam(defaultValue = "stack") String type) {
        requireSession(id);
        Long jobId = db.sql("""
                insert into jobs (session_id, type)
                select ?, ?
                where not exists (
                  select 1 from jobs where session_id = ? and type = ? and state in ('queued', 'running'))
                returning id
                """).params(id, type, id, type).query(Long.class).optional().orElse(null);
        if (jobId == null) {
            return ResponseEntity.ok(Map.of("queued", false)); // 이미 대기/실행 중
        }
        return ResponseEntity.status(ACCEPTED).body(Map.of("queued", true, "jobId", jobId));
    }

    @GetMapping("/{id}/result")
    Map<String, Object> result(@PathVariable String id) {
        var rows = db.sql("select path, metrics, created_at from results where session_id = ?")
                .param(id).query().listOfRows();
        if (!rows.isEmpty()) {
            var m = new HashMap<String, Object>(rows.get(0));
            m.put("state", "done");
            m.put("file", "/sessions/" + id + "/result/file");
            return m;
        }
        var jobs = db.sql("select state, error from jobs where session_id = ? order by id desc limit 1")
                .param(id).query().listOfRows();
        if (jobs.isEmpty()) return Map.of("state", "none");
        var m = new HashMap<String, Object>(jobs.get(0));
        m.values().removeIf(java.util.Objects::isNull);
        return m;
    }

    @GetMapping("/{id}/result/file")
    ResponseEntity<byte[]> resultFile(@PathVariable String id) {
        return file(db.sql("select path from results where session_id = ?")
                .param(id).query(String.class).optional().orElseThrow(SessionController::notFound));
    }

    private ResponseEntity<byte[]> file(String path) {
        byte[] body = storage.read(path);
        String name = path.substring(path.lastIndexOf('/') + 1);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_OCTET_STREAM_VALUE)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + "\"")
                .body(body);
    }

    private void requireSession(String id) {
        Integer one = db.sql("select 1 from sessions where id = ?")
                .param(id).query(Integer.class).optional().orElse(null);
        if (one == null) throw notFound();
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(NOT_FOUND);
    }
}
