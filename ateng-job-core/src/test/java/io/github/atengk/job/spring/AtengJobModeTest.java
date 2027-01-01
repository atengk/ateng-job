package io.github.atengk.job.spring;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link AtengJobMode} 解析契约、大小写与空白容错、非法值快速失败及启停语义单测。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class AtengJobModeTest {

    @Test
    void parsesMissingOrBlankAsAutoAndHandlesCaseInsensitiveValues() {
        assertThat(AtengJobMode.parse(null)).isEqualTo(AtengJobMode.AUTO);
        assertThat(AtengJobMode.parse("")).isEqualTo(AtengJobMode.AUTO);
        assertThat(AtengJobMode.parse("   \t\n ")).isEqualTo(AtengJobMode.AUTO);

        assertThat(AtengJobMode.parse("auto")).isEqualTo(AtengJobMode.AUTO);
        assertThat(AtengJobMode.parse("AUTO")).isEqualTo(AtengJobMode.AUTO);
        assertThat(AtengJobMode.parse(" Auto ")).isEqualTo(AtengJobMode.AUTO);

        assertThat(AtengJobMode.parse("embedded")).isEqualTo(AtengJobMode.EMBEDDED);
        assertThat(AtengJobMode.parse("EMBEDDED")).isEqualTo(AtengJobMode.EMBEDDED);
        assertThat(AtengJobMode.parse("  Embedded  ")).isEqualTo(AtengJobMode.EMBEDDED);

        assertThat(AtengJobMode.parse("remote")).isEqualTo(AtengJobMode.REMOTE);
        assertThat(AtengJobMode.parse("REMOTE")).isEqualTo(AtengJobMode.REMOTE);
        assertThat(AtengJobMode.parse("\tRemote\n")).isEqualTo(AtengJobMode.REMOTE);
    }

    @Test
    void rejectsInvalidModeValuesFailFastWithClearGuidance() {
        assertThatThrownBy(() -> AtengJobMode.parse("embed"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ateng.job.mode")
                .hasMessageContaining("embed")
                .hasMessageContaining("auto")
                .hasMessageContaining("embedded")
                .hasMessageContaining("remote");

        assertThatThrownBy(() -> AtengJobMode.parse("standalone"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("standalone");
    }

    @Test
    void exposesModePredicatesAndEnabledSemantics() {
        assertThat(AtengJobMode.AUTO.configValue()).isEqualTo("auto");
        assertThat(AtengJobMode.AUTO.allowsEmbedded()).isTrue();
        assertThat(AtengJobMode.AUTO.allowsRemote()).isTrue();

        assertThat(AtengJobMode.EMBEDDED.configValue()).isEqualTo("embedded");
        assertThat(AtengJobMode.EMBEDDED.allowsEmbedded()).isTrue();
        assertThat(AtengJobMode.EMBEDDED.allowsRemote()).isFalse();

        assertThat(AtengJobMode.REMOTE.configValue()).isEqualTo("remote");
        assertThat(AtengJobMode.REMOTE.allowsEmbedded()).isFalse();
        assertThat(AtengJobMode.REMOTE.allowsRemote()).isTrue();

        assertThat(AtengJobMode.isEnabledValue(null)).isTrue();
        assertThat(AtengJobMode.isEnabledValue("true")).isTrue();
        assertThat(AtengJobMode.isEnabledValue(" TRUE ")).isTrue();
        assertThat(AtengJobMode.isEnabledValue("false")).isFalse();
        assertThat(AtengJobMode.isEnabledValue("")).isFalse();
        assertThat(AtengJobMode.isEnabledValue("   ")).isFalse();
    }
}
