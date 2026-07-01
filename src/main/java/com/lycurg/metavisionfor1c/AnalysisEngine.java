package com.lycurg.metavisionfor1c;

import java.util.function.Consumer;

public interface AnalysisEngine {
    void loadAllData() throws Exception;

    void setMessageConsumer(Consumer<String> consumer);

    void setProgressCallback(Consumer<Double> callback);

    default void setAnalyzeCode(boolean analyzeCode) {
        // Optional capability for engines that can skip BSL analysis.
    }
}
