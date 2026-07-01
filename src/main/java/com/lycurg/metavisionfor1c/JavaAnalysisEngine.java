package com.lycurg.metavisionfor1c;

import java.util.function.Consumer;

public class JavaAnalysisEngine implements AnalysisEngine {
    private final UnifiedDataLoader loader;

    public JavaAnalysisEngine(String sourcePath) {
        this.loader = new UnifiedDataLoader(sourcePath);
    }

    @Override
    public void loadAllData() throws Exception {
        loader.loadAllData();
    }

    @Override
    public void setMessageConsumer(Consumer<String> consumer) {
        loader.setMessageConsumer(consumer);
    }

    @Override
    public void setProgressCallback(Consumer<Double> callback) {
        loader.setProgressCallback(callback);
    }

    @Override
    public void setAnalyzeCode(boolean analyzeCode) {
        loader.setAnalyzeCode(analyzeCode);
    }
}
