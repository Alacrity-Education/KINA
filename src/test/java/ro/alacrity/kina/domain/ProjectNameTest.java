package ro.alacrity.kina.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The project name rule of the audit log (DESIGN.md 3.9). */
class ProjectNameTest {

    @Test
    void trimsAndCollapsesEveryKindOfWhitespace() {
        assertThat(ProjectName.parse("  PSU-48V rev B  ").display()).isEqualTo("PSU-48V rev B");
        // tabs, newlines, carriage returns, non-breaking space (U+00A0) and the narrow one (U+202F)
        assertThat(ProjectName.parse("\t\u00a0PSU\t\t48V\r\n rev\u00a0\u202f B \n").display())
                .isEqualTo("PSU 48V rev B");
    }

    @Test
    void theKeyIsTheLowerCaseSpellingIndependentOfTheDefaultLocale() {
        Locale before = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            ProjectName project = ProjectName.parse("KINA Rev B");
            assertThat(project.display()).isEqualTo("KINA Rev B");
            assertThat(project.key()).isEqualTo("kina rev b");
        } finally {
            Locale.setDefault(before);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "\t\n", "\u00a0\u00a0"})
    void blankOrNullIsNoProject(String raw) {
        assertThat(ProjectName.parse(raw)).isNull();
        assertThat(ProjectName.displayOf(ProjectName.parse(raw))).isNull();
    }

    @Test
    void allowsOneHundredCharactersAndRefusesOneMore() {
        assertThat(ProjectName.parse("a".repeat(100)).display()).hasSize(100);
        assertThatThrownBy(() -> ProjectName.parse("a".repeat(101)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("100");
        // the limit applies to the normalised value
        assertThat(ProjectName.parse("  " + "a".repeat(100) + "  ").display()).hasSize(100);
    }

    @Test
    void theLimitCountsCodePointsNotUtf16Units() {
        String supplementary = "\uD83D\uDD0C";   // one code point, two chars
        assertThat(ProjectName.parse(supplementary.repeat(100)).display()).hasSize(200);
        assertThatThrownBy(() -> ProjectName.parse(supplementary.repeat(101)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\u0000b", "a\u0007b", "a\u001bb", "a\u007fb", "a\u0085b", "a\u009fb",
            // format characters: zero width space, right-to-left override, BOM, soft hyphen
            "a\u200bb", "a\u202eb", "\ufeffPSU", "a\u00adb"})
    void refusesControlAndFormatCharacters(String raw) {
        assertThatThrownBy(() -> ProjectName.parse(raw))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("control characters");
    }
}
