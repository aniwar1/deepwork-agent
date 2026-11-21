package io.github.aniwar1.deepwork.runtime;

final class HttpProblem extends RuntimeException {
    final int status;

    HttpProblem(int status, String code) {
        super(code);
        this.status = status;
    }
}
