package io.agentscope.examples.payroll.kb;

import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 知识库 FAQ 高置信直出配置（payroll.kb.faq.*），口径见 docs/kb-faq-es-compensation-spec.md §4.6。 */
@Component
public class KbFaqSettings {

    public enum Mode {
        OFF,
        SHADOW,
        ON
    }

    private final Mode mode;
    private final double fuzzyThreshold;
    private final double ambiguityMargin;
    private final int fuzzyMinLength;
    private final int maxTermsPerSeries;

    public KbFaqSettings(
            @Value("${payroll.kb.faq.mode:off}") String mode,
            @Value("${payroll.kb.faq.fuzzy-threshold:0.86}") double fuzzyThreshold,
            @Value("${payroll.kb.faq.ambiguity-margin:0.04}") double ambiguityMargin,
            @Value("${payroll.kb.faq.fuzzy-min-length:6}") int fuzzyMinLength,
            @Value("${payroll.kb.faq.max-terms-per-series:2000}") int maxTermsPerSeries) {
        this.mode = parseMode(mode);
        this.fuzzyThreshold = clamp(fuzzyThreshold);
        this.ambiguityMargin = clamp(ambiguityMargin);
        this.fuzzyMinLength = Math.max(1, fuzzyMinLength);
        this.maxTermsPerSeries = Math.max(1, maxTermsPerSeries);
    }

    private static Mode parseMode(String value) {
        if (value == null) {
            return Mode.OFF;
        }
        return switch (value.trim().toUpperCase(Locale.ROOT)) {
            case "ON" -> Mode.ON;
            case "SHADOW" -> Mode.SHADOW;
            default -> Mode.OFF;
        };
    }

    private static double clamp(double value) {
        if (Double.isNaN(value)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    public Mode mode() {
        return mode;
    }

    public String modeTag() {
        return mode.name().toLowerCase(Locale.ROOT);
    }

    public boolean off() {
        return mode == Mode.OFF;
    }

    public boolean shadow() {
        return mode == Mode.SHADOW;
    }

    public boolean on() {
        return mode == Mode.ON;
    }

    public double fuzzyThreshold() {
        return fuzzyThreshold;
    }

    public double ambiguityMargin() {
        return ambiguityMargin;
    }

    public int fuzzyMinLength() {
        return fuzzyMinLength;
    }

    public int maxTermsPerSeries() {
        return maxTermsPerSeries;
    }
}
