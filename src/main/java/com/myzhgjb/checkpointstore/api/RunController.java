package com.myzhgjb.checkpointstore.api;

import com.myzhgjb.checkpointstore.durability.DurabilityBenchmark;
import com.myzhgjb.checkpointstore.engine.RunEngine;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检查点工作台 REST 接口。
 */
@RestController
@RequestMapping("/api")
public class RunController {

    private final RunEngine engine;
    private final DurabilityBenchmark durabilityBenchmark;

    public RunController(RunEngine engine, DurabilityBenchmark durabilityBenchmark) {
        this.engine = engine;
        this.durabilityBenchmark = durabilityBenchmark;
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        Map<String, Object> m = new LinkedHashMap<>(engine.dashboard());
        m.put("lastBench", durabilityBenchmark.last());
        return m;
    }

    @GetMapping("/runs")
    public List<Map<String, Object>> runs() {
        return engine.listRuns();
    }

    public record CreateRunRequest(String title) {
    }

    @PostMapping("/runs")
    public Map<String, Object> create(@RequestBody(required = false) CreateRunRequest req) {
        String title = req == null || req.title() == null || req.title().isBlank()
                ? "新建 Agent 任务" : req.title();
        return Map.of("run", engine.create(title).toView());
    }

    @GetMapping("/runs/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        return engine.detail(id);
    }

    @GetMapping("/runs/{id}/checkpoints")
    public List<Map<String, Object>> checkpoints(@PathVariable String id) {
        return engine.checkpointsOf(id);
    }

    @PostMapping("/runs/{id}/advance")
    public Map<String, Object> advance(@PathVariable String id) {
        return Map.of("run", engine.advance(id).toView());
    }

    @PostMapping("/runs/{id}/step")
    public Map<String, Object> step(@PathVariable String id) {
        return Map.of("run", engine.stepOnce(id).toView());
    }

    @PostMapping("/runs/{id}/crash")
    public Map<String, Object> crash(@PathVariable String id,
                                     @RequestParam(defaultValue = "3") int after) {
        return engine.crash(id, after);
    }

    @PostMapping("/runs/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("run", engine.resume(id).toView());
        m.put("compare", engine.compare(id));
        return m;
    }

    @GetMapping("/runs/{id}/compare")
    public Map<String, Object> compare(@PathVariable String id) {
        return engine.compare(id);
    }

    @PostMapping("/runs/{id}/corrupt-line")
    public Map<String, Object> corrupt(@PathVariable String id) {
        return engine.corruptionDrill(id);
    }

    @PostMapping("/durability/benchmark")
    public Map<String, Object> benchmark(@RequestParam(defaultValue = "300") int count) {
        return durabilityBenchmark.run(count);
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        engine.reset();
        return Map.of("ok", true, "message", "演示数据已重置");
    }

    /** 统一异常出口：业务异常转成可读 JSON，而不是 500 堆栈 */
    @ExceptionHandler
    public ResponseEntity<Map<String, Object>> handle(Exception e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getClass().getSimpleName());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }
}
