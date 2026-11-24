package com.skygoto.server;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * model_versions: AI-1 재학습 가중치, AI-3 .tflite + model_card.json 배포 (3.6 / 4절).
 * 앱은 card 가 맞지 않으면 모델을 올리지 않으므로 card 를 그대로 같이 내려준다.
 */
@RestController
@RequestMapping("/models")
class ModelController {

    private final JdbcClient db;
    private final Storage storage;

    ModelController(JdbcClient db, Storage storage) {
        this.db = db;
        this.storage = storage;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Map<String, Object> register(@RequestParam String name, @RequestParam String version,
                                 @RequestPart("file") MultipartFile file,
                                 @RequestPart(value = "card", required = false) String card) {
        if (!name.matches("[A-Za-z0-9_-]{1,32}") || !version.matches("[A-Za-z0-9_.-]{1,32}")) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "bad name/version");
        }
        byte[] body;
        try {
            body = file.getBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String ext = file.getOriginalFilename() != null && file.getOriginalFilename().contains(".")
                ? file.getOriginalFilename().substring(file.getOriginalFilename().lastIndexOf('.')) : ".bin";
        String path = storage.put("models", name + "_" + version + ext.replaceAll("[^A-Za-z0-9.]", ""), body, false)
                .toString().replace('\\', '/');
        db.sql("""
                insert into model_versions (name, version, path, card) values (?, ?, ?, ?)
                on conflict (name, version) do update set path = excluded.path, card = excluded.card
                """).params(name, version, path, card).update();
        return Map.of("name", name, "version", version, "path", path);
    }

    @GetMapping("/{name}/latest")
    Map<String, Object> latest(@PathVariable String name) {
        var rows = db.sql("""
                select name, version, card, created_at from model_versions
                where name = ? order by created_at desc, id desc limit 1
                """).param(name).query().listOfRows();
        if (rows.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "no model " + name);
        var row = rows.get(0);
        var m = new java.util.HashMap<String, Object>(row);
        m.put("file", "/models/" + name + "/" + row.get("version") + "/file");
        return m;
    }

    @GetMapping("/{name}/{version}/file")
    ResponseEntity<byte[]> file(@PathVariable String name, @PathVariable String version) {
        String path = db.sql("select path from model_versions where name = ? and version = ?")
                .params(name, version).query(String.class).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_OCTET_STREAM_VALUE)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + path.substring(path.lastIndexOf('/') + 1) + "\"")
                .body(storage.read(path));
    }
}
