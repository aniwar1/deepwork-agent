package io.github.aniwar1.deepwork.runtime;

import java.util.List;

import static io.github.aniwar1.deepwork.runtime.ResearchRun.*;

interface ResearchBackend {
    String name();
    List<String> plan(String question);
    List<Source> search(String query);
    Report synthesize(String question, List<Source> sources);

    final class Demo implements ResearchBackend {
        private static final List<Source> PUBLIC_FIXTURES = List.of(
                new Source(null, "WHATWG · Server-Sent Events",
                        "https://html.spec.whatwg.org/multipage/server-sent-events.html",
                        "浏览器断线重连时可通过 Last-Event-ID 发送上次记录的事件 ID，服务端据此补发事件。"),
                new Source(null, "AWS Builders’ Library · Making retries safe with idempotent APIs",
                        "https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/",
                        "调用方提供唯一请求标识，让服务识别超时后的请求重试并返回语义等价的结果。"));

        @Override
        public String name() {
            return "demo";
        }

        @Override
        public List<String> plan(String question) {
            return List.of("事件重放、断线与恢复", "执行恢复与幂等重试请求");
        }

        @Override
        public List<Source> search(String query) {
            List<DocumentLibrary.Chunk> index = List.of(
                    new DocumentLibrary.Chunk(0, "", "浏览器事件重放断线恢复 SSE cursor reconnection events"),
                    new DocumentLibrary.Chunk(1, "", "任务可靠执行恢复幂等重试请求 idempotency retries requests"));
            return PassageRanker.top(query, index, 1).stream()
                    .map(match -> PUBLIC_FIXTURES.get(match.ordinal())).toList();
        }

        @Override
        public Report synthesize(String question, List<Source> sources) {
            List<Finding> findings = sources.stream().limit(8)
                    .map(source -> new Finding(source.excerpt(), List.of(source.id()))).toList();
            return new Report(findings, List.of("这是离线演示，结论来自固定公开资料或上传文件的摘录。"));
        }
    }
}
