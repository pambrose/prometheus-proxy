package io.prometheus.agent.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

// The docs site's Spring Boot Starter page gives a table of the starter's properties, with their defaults. Nothing else
// tied it to the properties, so a property renamed or removed, or the stop timeout's default changed, left the page
// behind (December 16 tests review, #55). It's checked against the configuration metadata the jar carries, which IDEs
// complete the properties from. The build makes the page an input of this task.
class PropertiesPageTest {
  private static final Path PAGE = Path.of("../website/prometheus-proxy/docs/spring-boot-starter.md");
  private static final String PREFIX = "prometheus-proxy.agent.";
  private static final Pattern CODE = Pattern.compile("`([^`]+)`");
  private static final Pattern DEFAULT_VALUE = Pattern.compile("`([^`]+)`");
  private static final Pattern TABLE_HEADER = Pattern.compile("\\|\\s*Property\\s*\\|\\s*Default\\s*\\|.*");

  // A property the table describes in another property's row, by that property: the login's username, in its
  // password's
  private static final Map<String, String> DESCRIBED_IN_ROW = Map.of("dashboard.username", "dashboard.password");

  // A row of the page's table: the properties its first cell names, its Default cell, and what it says of them
  private record Row(List<String> names, String defaultCell, String text) {
    // Each property as the metadata names it: a map's, such as labels.<name>, or a list's, paths[n].url, by its own
    List<String> properties() {
      return names.stream().map(name -> name.replaceAll("\\[n].*|\\.<[a-z]+>$", "")).distinct().toList();
    }
  }

  @Test
  void everyPropertyThePageGivesIsTheStartersAndEveryOneHasARow() throws IOException {
    List<Row> rows = rows();
    assertThat(rows).hasSizeGreaterThan(15);
    List<String> listed = rows.stream().flatMap(row -> row.properties().stream()).toList();
    List<String> properties = propertyNames();

    assertThat(listed).allSatisfy(property -> assertThat(properties).contains(property));
    assertThat(properties)
        .allSatisfy(property -> assertThat(listed).as("the row of " + property).contains(
            DESCRIBED_IN_ROW.getOrDefault(property, property)));
    DESCRIBED_IN_ROW.forEach((property, owner) -> assertThat(row(rows, owner).text()).contains("`" + property + "`"));
  }

  // A Default cell of one value in backticks, as `30s`, is the metadata's default; one described in words, as the
  // agent's name's, is the starter's choice at run time, which the metadata doesn't give.
  @Test
  void theDefaultsThePageGivesAreTheMetadatas() throws IOException {
    List<Row> rows = rows();
    Map<String, String> given = new LinkedHashMap<>();
    for (Row row : rows) {
      Matcher value = DEFAULT_VALUE.matcher(row.defaultCell());
      if (value.matches()) {
        assertThat(row.properties()).hasSize(1);
        given.put(row.properties().get(0), value.group(1));
      }
    }
    Map<String, String> defaults = metadataDefaults();
    DESCRIBED_IN_ROW.keySet().forEach(property -> {
      String value = defaults.remove(property);
      if (value != null) {
        assertThat(row(rows, DESCRIBED_IN_ROW.get(property)).text()).contains("`" + value + "`");
      }
    });

    assertThat(given).isEqualTo(defaults);
  }

  // The paths list's entries are objects, whose fields the metadata doesn't list: the paths row names each, as
  // paths[n].path or .username, or .labels.<name> for a map
  @Test
  void thePathsRowNamesEachFieldOfAnEntry() throws IOException {
    Row paths = row(rows(), "paths");
    String row = paths.names().stream().map(name -> "`" + name + "`").collect(Collectors.joining(", ")) + paths.text();
    List<String> fields =
        Arrays.stream(PrometheusProxyAgentProperties.Target.class.getDeclaredFields())
            .filter(field -> !Modifier.isStatic(field.getModifiers()))
            .map(Field::getName)
            .toList();
    assertThat(fields).contains("url", "labels");

    assertThat(fields).allSatisfy(field -> assertThat(row).containsPattern("\\." + kebab(field) + "[`.]"));
  }

  @Test
  void theTablesRowsAreReadAsThePageWritesThem() throws IOException {
    List<Row> rows = rows();
    assertThat(row(rows, "dashboard.host").names()).containsExactly("dashboard.port", "dashboard.host");
    assertThat(row(rows, "paths").names()).containsExactly("paths[n].path", "paths[n].url");
    assertThat(row(rows, "labels").names()).containsExactly("labels.<name>");
  }

  // The rows of the table whose header's first cell is Property, each property in its first cell in backticks; a
  // property that starts with a dot, as `.host` after `dashboard.port`, replaces the last part of the one before it.
  private static List<Row> rows() throws IOException {
    List<String> lines = Files.readAllLines(PAGE);
    int header = 0;
    while (header < lines.size() && !TABLE_HEADER.matcher(lines.get(header)).matches()) {
      header++;
    }
    List<Row> rows = new ArrayList<>();
    for (int i = header + 2; i < lines.size() && lines.get(i).startsWith("|"); i++) {
      String line = lines.get(i).strip();
      String[] cells = line.substring(1, line.length() - 1).split("\\|", -1);
      List<String> names = new ArrayList<>();
      Matcher name = CODE.matcher(cells[0]);
      while (name.find()) {
        String found = name.group(1);
        names.add(found.startsWith(".") && !names.isEmpty()
            ? names.get(names.size() - 1).replaceAll("\\.[^.]*$", "") + found
            : found);
      }
      rows.add(new Row(names, cells[1].strip(), cells[2].strip()));
    }
    return rows;
  }

  private static Row row(List<Row> rows, String property) {
    return rows.stream().filter(row -> row.properties().contains(property)).findFirst().orElseThrow();
  }

  private static List<String> propertyNames() throws IOException {
    List<String> names = metadata("$.properties[*].name");
    return names.stream().map(name -> name.substring(PREFIX.length())).toList();
  }

  // The defaults the metadata gives, by property, as the page writes them
  private static Map<String, String> metadataDefaults() throws IOException {
    List<Map<String, Object>> properties = metadata("$.properties[*]");
    return properties.stream()
        .filter(property -> property.containsKey("defaultValue"))
        .collect(Collectors.toMap(
            property -> ((String) property.get("name")).substring(PREFIX.length()),
            property -> String.valueOf(property.get("defaultValue")),
            (a, b) -> a,
            LinkedHashMap::new));
  }

  private static <T> T metadata(String path) throws IOException {
    try (InputStream in = PropertiesPageTest.class.getResourceAsStream("/META-INF/spring-configuration-metadata.json")) {
      assertThat(in).isNotNull();
      return JsonPath.parse(in).read(path);
    }
  }

  // A field's name as a property's, metricsPort as metrics-port
  private static String kebab(String field) {
    return field.replaceAll("([a-z])([A-Z])", "$1-$2").toLowerCase();
  }
}
