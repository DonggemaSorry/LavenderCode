package com.lavendercode.core.subagent;

import com.lavendercode.core.tool.*;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class ToolFilterTest {

    @BeforeEach
    void setup() {
        ToolRegistry.clear();
        ToolRegistry.register(stub("Agent"));
        ToolRegistry.register(stub("read_file"));
        ToolRegistry.register(stub("write_file"));
        ToolRegistry.register(stub("execute_command"));
        ToolRegistry.register(stub("install_skill"));
        ToolRegistry.register(stub("mcp_server_tool"));
    }

    @AfterEach
    void cleanup() {
        ToolRegistry.clear();
    }

    @Test
    void definedAgentRemovesAgentTool() {
        var def = new AgentDefinition("explore", "d", List.of(), List.of("write_file"),
            "inherit", 25, null, false, "", "body", AgentCatalog.Source.BUILTIN);
        Set<String> allowed = ToolFilter.filter(def, false, false);
        assertThat(allowed).contains("read_file").doesNotContain("Agent", "write_file");
    }

    @Test
    void forkBackgroundAddsAgentBackForIntercept() {
        var def = AgentDefinition.forkBase("boiler");
        Set<String> allowed = ToolFilter.filter(def, true, true);
        assertThat(allowed).contains("Agent", "read_file", "write_file");
    }

    @Test
    void builtinReadOnlyRolesExcludeCommandsAndExternalMutations() {
        var catalog = new AgentCatalog();
        catalog.loadBuiltinFromClasspath();
        for (String role : List.of("explore", "plan")) {
            assertThat(ToolFilter.filter(catalog.resolve(role), false, false))
                .as(role).containsOnly("read_file");
        }
    }

    @Test
    void explicitDenyAlsoAppliesToTeamToolsAddedToARestrictedRole() {
        ToolRegistry.register(stub("TeamTaskList"));
        ToolRegistry.register(stub("TeamTaskUpdate"));
        var def = new AgentDefinition("explore", "d", List.of("read_file"), List.of("TeamTaskUpdate"),
            "inherit", 25, null, false, "", "body", AgentCatalog.Source.BUILTIN);
        var defs = ToolFilter.filterDefinitions(def, false, true, true);
        assertThat(defs).extracting(ToolDefinition::name)
            .containsExactlyInAnyOrder("TeamTaskList", "read_file");
    }

    static Tool stub(String name) {
        return new Tool() {
            public String name() { return name; }
            public String description() { return "d"; }
            public ToolParameterSchema parameters() {
                return new ToolParameterSchema("object", Map.of(), List.of());
            }
            public ToolResult execute(Map<String, Object> p) {
                return ToolResult.success("ok", "");
            }
        };
    }
}
