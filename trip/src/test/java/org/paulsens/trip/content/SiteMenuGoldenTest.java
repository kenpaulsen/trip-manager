package org.paulsens.trip.content;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.SitePage;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

/**
 * Holds {@link SiteMenu} to the golden answers in {@code src/test/resources/content/site-menu-golden.json}: for
 * each fixed stored list, the tree it reads as ({@link SiteMenu#normalize}), what the next write stores
 * ({@link SiteMenu#stored}) and where a new row of each menu goes ({@link SiteMenu#newRowIndex}).
 *
 * <p>The file is the machine check between this class and its Python port. The private repo's ops scripts carry
 * a port of these rules for their self-tests ({@code scripts/site_pages_lib.py}), which reads this same file from
 * the checkout beside it and must give the same answers. So a rule changed here fails this test until the file is
 * regenerated ({@code -Dsitemenu.golden.write=true}), and the regenerated file fails the scripts' self-tests until
 * the port follows. Nothing here names the private repo's files beyond that sentence, and this repo reads none.
 */
public class SiteMenuGoldenTest {

    /** Relative to the module, which is where surefire runs. */
    private static final Path GOLDEN = Path.of("src", "test", "resources", "content", "site-menu-golden.json");
    private static final String WRITE = "sitemenu.golden.write";
    private static final TypeReference<List<SitePage>> ROWS = new TypeReference<>() {
    };

    /** The app's own mapper, so a row is written here exactly as an organization's is stored. */
    private final ObjectMapper mapper = DAO.createObjectMapper();

    @Test
    public void siteMenuGivesTheGoldenAnswers() throws IOException {
        final ObjectNode golden = (ObjectNode) mapper.readTree(Files.readString(GOLDEN));
        final JsonNode cases = golden.get("cases");
        assertTrue(cases.size() >= 6, "the golden file lost its cases: " + cases.size());
        final List<String> wrong = new ArrayList<>();
        for (final JsonNode one : cases) {
            final ObjectNode expected = (ObjectNode) one;
            final ObjectNode answers = answersFor(mapper.convertValue(expected.get("stored"), ROWS));
            if (!answers.equals(expected.deepCopy().without(List.of("name", "stored")))) {
                wrong.add(expected.get("name").asText());
            }
            expected.setAll(answers);
        }
        if (Boolean.getBoolean(WRITE)) {
            Files.writeString(GOLDEN, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(golden) + "\n");
            return;
        }
        assertEquals(wrong, List.of(), "SiteMenu no longer gives the golden answers for these lists. If the rule"
                + " was meant to change, regenerate the file (-D" + WRITE + "=true) and change the Python port in"
                + " the private repo's scripts/site_pages_lib.py, whose self-test reads the same file");
    }

    /** What {@link SiteMenu} answers for one stored list, as the golden file holds it. */
    private ObjectNode answersFor(final List<SitePage> stored) {
        final List<SitePage> tree = SiteMenu.normalize(stored);
        final List<SitePage> storedAs = SiteMenu.stored(stored);
        final Map<String, Integer> newRowIndex = new LinkedHashMap<>();
        // "" stands for the menu bar: JSON has no null key.
        newRowIndex.put("", SiteMenu.newRowIndex(storedAs, null));
        storedAs.stream().filter(SiteMenu::holdsRows)
                .forEach(menu -> newRowIndex.put(menu.name(), SiteMenu.newRowIndex(storedAs, menu.name())));
        final ObjectNode answers = mapper.createObjectNode();
        answers.set("normalized", mapper.valueToTree(tree));
        answers.set("storedAs", mapper.valueToTree(storedAs));
        answers.set("newRowIndex", mapper.valueToTree(newRowIndex));
        return answers;
    }
}
