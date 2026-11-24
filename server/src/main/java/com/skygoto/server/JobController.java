package com.skygoto.server;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * 합성 워커용 작업 큐. 브로커 없이 jobs 테이블 + SELECT ... FOR UPDATE SKIP LOCKED (ADR-007).
 * 워커는 DB에 직접 붙지 않고 이 API만 쓴다.
 */
@RestController
@RequestMapping("/jobs")
class JobController {

    private final JdbcClient db;
    private final Storage storage;

    JobController(JdbcClient db, Storage storage) {
        this.db = db;
        this.storage = storage;
    }

    @PostMapping("/claim")
    @Transactional
    Map<String, Object> claim(@RequestParam(required = false) String type) {
        var rows = db.sql("""
                        update jobs set state = 'running', attempts = attempts + 1, locked_at = now()
                        where id = (
                          select id from jobs
                          where state = 'queued' and (cast(? as text) is null or type = ?)
                          order by id
                          for update skip locked
                          limit 1)
                        returning id, session_id, type, attempts
                        """).params(type, type).query().listOfRows();
        return rows.isEmpty() ? Map.of() : rows.get(0);   // 빈 객체 = 할 일 없음
    }

    @PostMapping("/{jobId}/complete")
    Map<String, Object> complete(@PathVariable long jobId,
                                 @RequestPart("file") MultipartFile file,
                                 @RequestPart(value = "metrics", required = false) String metrics) {
        String sessionId = sessionOf(jobId);
        byte[] body;
        try {
            body = file.getBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String name = "result_" + (file.getOriginalFilename() == null ? "stack.png"
                : file.getOriginalFilename().replaceAll("[^A-Za-z0-9_.-]", "_"));
        String path = storage.put(sessionId, name, body, false).toString().replace('\\', '/');

        db.sql("""
                insert into results (session_id, path, metrics) values (?, ?, ?)
                on conflict (session_id) do update set path = excluded.path, metrics = excluded.metrics
                """).params(sessionId, path, metrics).update();
        db.sql("update jobs set state = 'done', error = null where id = ?").param(jobId).update();
        return Map.of("sessionId", sessionId, "path", path);
    }

    /** attempts 3회까지 재시도, 그 뒤엔 failed로 남긴다. */
    @PostMapping("/{jobId}/fail")
    Map<String, Object> fail(@PathVariable long jobId, @RequestBody(required = false) String error) {
        sessionOf(jobId);
        String state = db.sql("""
                update jobs
                set state = case when attempts >= 3 then 'failed' else 'queued' end, error = ?
                where id = ?
                returning state
                """).params(error, jobId).query(String.class).single();
        return Map.of("state", state);
    }

    @GetMapping
    java.util.List<Map<String, Object>> list(@RequestParam(defaultValue = "50") int limit) {
        return db.sql("select * from jobs order by id desc limit ?").param(Math.min(limit, 500))
                .query().listOfRows();
    }

    private String sessionOf(long jobId) {
        return db.sql("select session_id from jobs where id = ?").param(jobId)
                .query(String.class).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "no job " + jobId));
    }
}
