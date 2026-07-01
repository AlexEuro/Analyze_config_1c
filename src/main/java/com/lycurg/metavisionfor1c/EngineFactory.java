package com.lycurg.metavisionfor1c;

public final class EngineFactory {
    private EngineFactory() {
    }

    public static AnalysisEngine create(EngineType type, String sourcePath) {
        return switch (type) {
            case JAVA -> new JavaAnalysisEngine(sourcePath);
            case RUST -> new RustAnalysisEngine(sourcePath);
        };
    }
}
