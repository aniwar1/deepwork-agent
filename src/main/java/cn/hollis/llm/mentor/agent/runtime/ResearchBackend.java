package cn.hollis.llm.mentor.agent.runtime;

import java.util.List;

import static cn.hollis.llm.mentor.agent.runtime.ResearchRun.*;

interface ResearchBackend {
    String name();
    List<String> plan(String question);
    List<Source> search(String query);
    Report synthesize(String question, List<Source> sources);

    final class Demo implements ResearchBackend {
        @Override
        public String name() {
            return "demo";
        }

        @Override
        public List<String> plan(String question) {
            return List.of("事件重放与断线续读", "执行恢复与重复提交");
        }

        @Override
        public List<Source> search(String query) {
            return switch (query) {
                case "事件重放与断线续读" -> List.of(
                        new Source(null, "WHATWG · Server-Sent Events",
                                "https://html.spec.whatwg.org/multipage/server-sent-events.html",
                                "客户端重连时可发送 Last-Event-ID，服务端据此决定从哪里继续。"));
                case "执行恢复与重复提交" -> List.of(
                        new Source(null, "AWS Builders’ Library · Making retries safe with idempotent APIs",
                                "https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/",
                                "调用方提供唯一请求标识，以便服务识别重试并返回语义等价的结果。"));
                default -> throw new IllegalArgumentException("Unknown demo query");
            };
        }

        @Override
        public Report synthesize(String question, List<Source> sources) {
            return new Report(List.of(
                    new Finding("把订阅游标与执行状态分开，客户端重连时可以补读已提交事件。", List.of("S1")),
                    new Finding("提交端保留稳定的幂等键，超时后可安全重试同一个业务请求。", List.of("S2"))
            ), List.of("演示使用固定材料，当前问题的实际业务数据需要另行核实。"));
        }
    }
}
