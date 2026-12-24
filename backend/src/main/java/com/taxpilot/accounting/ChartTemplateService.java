package com.taxpilot.accounting;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.accounting.AccountingRepositories.LedgerAccountRepository;
import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.Client;
import com.taxpilot.clients.ClientService;
import com.taxpilot.clients.EntityType;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.security.CurrentUser;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Starting charts of accounts: built-in ones per kind of entity, and the firm's own, which are kept as numbered versions.
 * Ledgers the software posts to by itself keep their system code in every template, whatever they are called.
 */
@Service
public class ChartTemplateService {

    private static final String BASE = "accounting/coa-template-in-v1.json", BUILT_IN = "accounting/chart-templates.json", SYSTEM = "IN-STANDARD:";
    /** Invoices, GST, TDS, stock and the year-end close post to these. */
    static final Set<String> REQUIRED = Set.of("1130", "1141", "1142", "1143", "1144", "1150", "2110", "2121", "2122", "2123", "2124", "2125", "2130", "3200", "5400");

    public record TemplateAccount(@NotBlank @Size(max = 20) String code, @NotBlank @Size(max = 150) String name, @NotNull String type, boolean group, String parent,
                                  @Size(max = 30) String subtype, String systemCode) {
    }

    public record Template(String code, int version, String name, String description, List<String> entityTypes, boolean builtIn, boolean retired, List<TemplateAccount> accounts) {
    }

    public record Summary(String code, int version, String name, String description, List<String> entityTypes, boolean builtIn, boolean retired, int accountCount) {
    }

    public record TemplateRequest(@NotBlank @Size(max = 120) String name, @Size(max = 500) String description, List<EntityType> entityTypes, @NotEmpty @Size(max = 1000) List<@Valid TemplateAccount> accounts, Integer version) {
    }

    public record ApplyRequest(@NotNull UUID clientId, String template) {
    }

    /** What the newest version of a client's template has that the client's chart does not. */
    public record Update(String template, String name, int appliedVersion, int latestVersion, List<TemplateAccount> missing) {
    }

    private record RawAccount(String code, String name, String type, Boolean group, String parent, String subtype) {
    }

    private record RawBase(String templateId, int version, String description, List<RawAccount> accounts) {
    }

    private record RawTemplate(String code, int version, String name, String description, List<String> entityTypes, List<String> remove, Map<String, String> rename, List<RawAccount> add) {
    }

    private final LedgerAccountRepository accounts;
    private final ClientService clients;
    private final AuditService audit;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final Map<String, Template> builtIn;

    public ChartTemplateService(LedgerAccountRepository accounts, ClientService clients, AuditService audit, JdbcTemplate jdbc, JsonMapper json) {
        this.accounts = accounts;
        this.clients = clients;
        this.audit = audit;
        this.jdbc = jdbc;
        this.json = json;
        this.builtIn = loadBuiltIn(json);
    }

    static Map<String, Template> loadBuiltIn(JsonMapper json) {
        try (InputStream base = new ClassPathResource(BASE).getInputStream(); InputStream variants = new ClassPathResource(BUILT_IN).getInputStream()) {
            RawBase b = json.readValue(base, RawBase.class);
            Map<String, Template> out = new LinkedHashMap<>();
            for (RawTemplate t : json.readValue(variants, new TypeReference<List<RawTemplate>>() { })) {
                List<TemplateAccount> list = new ArrayList<>();
                for (RawAccount a : b.accounts()) {
                    if (t.remove().contains(a.code())) continue;
                    list.add(new TemplateAccount(a.code(), t.rename().getOrDefault(a.code(), a.name()), a.type(), Boolean.TRUE.equals(a.group()), a.parent(), a.subtype(), SYSTEM + a.code()));
                }
                t.add().forEach(a -> list.add(new TemplateAccount(a.code(), a.name(), a.type(), Boolean.TRUE.equals(a.group()), a.parent(), a.subtype(), t.code() + ":" + a.code())));
                list.sort(Comparator.comparing(TemplateAccount::code));
                out.put(t.code(), new Template(t.code(), t.version(), t.name(), t.description(), t.entityTypes(), true, false, check(list)));
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---------------------------------------------------------------- reading

    @Transactional(readOnly = true)
    public List<Summary> list() {
        List<Template> all = new ArrayList<>(builtIn.values());
        jdbc.queryForList("select distinct code from chart_templates order by code", String.class).forEach(c -> all.add(find(c, null)));
        return all.stream().map(t -> new Summary(t.code(), t.version(), t.name(), t.description(), t.entityTypes(), t.builtIn(), t.retired(), (int) t.accounts().stream().filter(a -> !a.group()).count())).toList();
    }

    @Transactional(readOnly = true)
    public Template find(String code, Integer version) {
        if (builtIn.containsKey(code)) return builtIn.get(code);
        return jdbc.query("select * from chart_templates where code = ? and (?::int is null or version_no = ?) order by version_no desc limit 1", (rs, i) -> new Template(rs.getString("code"), rs.getInt("version_no"),
                rs.getString("name"), rs.getString("description"), Arrays.stream(rs.getString("entity_types").split(",")).filter(s -> !s.isBlank()).toList(), false, rs.getBoolean("retired"),
                json.readValue(rs.getString("accounts"), new TypeReference<List<TemplateAccount>>() { })), code, version, version).stream().findFirst().orElseThrow(() -> ApiException.notFound("Chart template"));
    }

    /** The firm's own template for this kind of entity comes before the built-in one. */
    @Transactional(readOnly = true)
    public Template suggestedFor(EntityType type) {
        List<Summary> fits = list().stream().filter(s -> !s.retired() && s.entityTypes().contains(type.name())).toList();
        return fits.stream().filter(s -> !s.builtIn()).findFirst().or(() -> fits.stream().findFirst()).map(s -> find(s.code(), null)).orElseGet(() -> builtIn.get("IN-STANDARD"));
    }

    // ---------------------------------------------------------------- the firm's own templates

    @Transactional
    public Template create(TemplateRequest r) {
        int next = jdbc.queryForObject("select coalesce(max(substring(code from 6)::int), 0) + 1 from chart_templates where organisation_id = ?", Integer.class, Organisations.current());
        return save("FIRM-" + next, 1, r);
    }

    @Transactional
    public Template update(String code, TemplateRequest r) {
        if (builtIn.containsKey(code)) throw ApiException.conflict("BUILT_IN", "Built-in charts cannot be changed. Copy this one and change the copy.");
        Template now = find(code, null);
        if (r.version() == null || r.version() != now.version()) throw ApiException.conflict("STALE_VERSION", "This chart was changed by someone else. Reload and try again.");
        return save(code, now.version() + 1, r);
    }

    private Template save(String code, int version, TemplateRequest r) {
        List<TemplateAccount> list = r.accounts().stream().map(a -> new TemplateAccount(a.code().trim().toUpperCase(), a.name().trim(), a.type(), a.group(), blank(a.parent()), blank(a.subtype()), systemCode(a, code))).collect(Collectors.toList());
        check(list);
        String types = r.entityTypes() == null ? "" : r.entityTypes().stream().map(Enum::name).distinct().collect(Collectors.joining(","));
        jdbc.update("insert into chart_templates (organisation_id, code, version_no, name, description, entity_types, accounts, created_by) values (?,?,?,?,?,?,?::jsonb,?)", Organisations.current(), code, version,
                r.name().trim(), blank(r.description()), types, json.writeValueAsString(list), CurrentUser.require().id());
        audit.record("CHART_TEMPLATE_SAVED", "CHART_TEMPLATE", null, null, Map.of("template", code, "version", version, "accounts", list.size()));
        return find(code, version);
    }

    @Transactional
    public void retire(String code, boolean retired) {
        if (jdbc.update("update chart_templates set retired = ? where code = ?", retired, code) == 0) throw ApiException.notFound("Chart template");
        audit.record(retired ? "CHART_TEMPLATE_RETIRED" : "CHART_TEMPLATE_RESTORED", "CHART_TEMPLATE", null, null, Map.of("template", code));
    }

    private static String systemCode(TemplateAccount a, String template) {
        String s = blank(a.systemCode());
        return s != null && s.matches("IN-[A-Z]+:[0-9]{1,6}") ? s : template + ":" + a.code().trim().toUpperCase();
    }

    /** Returns the accounts with parents before children, or explains what is wrong. */
    static List<TemplateAccount> check(List<TemplateAccount> list) {
        Map<String, TemplateAccount> byCode = new HashMap<>();
        Set<String> system = new HashSet<>();
        for (TemplateAccount a : list) {
            if (!a.code().matches("[A-Z0-9.-]{1,20}")) throw ApiException.field("accounts", "Code " + a.code() + ": use up to 20 letters, digits, dots or hyphens");
            if (byCode.put(a.code(), a) != null) throw ApiException.field("accounts", "Code " + a.code() + " is used twice");
            if (!system.add(a.systemCode())) throw ApiException.field("accounts", "Two accounts share the system ledger " + a.systemCode());
            if (Arrays.stream(AccountType.values()).noneMatch(t -> t.name().equals(a.type()))) throw ApiException.field("accounts", "Account " + a.code() + " has no valid type");
        }
        for (TemplateAccount a : list) {
            if (a.parent() == null) continue;
            TemplateAccount p = byCode.get(a.parent());
            if (p == null) throw ApiException.field("accounts", "Account " + a.code() + " sits under " + a.parent() + ", which is not in the chart");
            if (!p.group()) throw ApiException.field("accounts", "Account " + p.code() + " must be a group because " + a.code() + " sits under it");
            if (!p.type().equals(a.type())) throw ApiException.field("accounts", "Account " + a.code() + " must have the same type as its group " + p.code());
        }
        List<String> missing = REQUIRED.stream().filter(c -> list.stream().noneMatch(a -> !a.group() && (SYSTEM + c).equals(a.systemCode()))).sorted().toList();
        if (!missing.isEmpty()) throw ApiException.field("accounts", "These ledgers are needed for invoices, GST, TDS or the year-end close and cannot be removed: " + String.join(", ", missing));
        List<TemplateAccount> out = new ArrayList<>();
        Set<String> placed = new HashSet<>();
        while (out.size() < list.size()) {
            int before = out.size();
            for (TemplateAccount a : list) if (!placed.contains(a.code()) && (a.parent() == null || placed.contains(a.parent()))) {
                out.add(a);
                placed.add(a.code());
            }
            if (out.size() == before) throw ApiException.field("accounts", "Some groups sit under each other in a circle");
        }
        return out;
    }

    // ---------------------------------------------------------------- clients

    @Transactional
    public Template apply(UUID clientId, String code) {
        Client client = clients.findOpen(clientId);
        if (accounts.existsByClientId(clientId)) {
            throw ApiException.conflict("COA_EXISTS", "This client already has a chart of accounts. Add or edit accounts individually.");
        }
        Template t = code == null || code.isBlank() ? suggestedFor(client.getEntityType()) : find(code, null);
        if (t.retired()) throw ApiException.conflict("RETIRED", "This chart is retired. Choose another one.");
        add(clientId, check(t.accounts()), new HashMap<>());
        remember(clientId, t);
        audit.record("COA_TEMPLATE_APPLIED", "CLIENT", clientId, clientId, Map.of("template", t.code(), "version", t.version(), "accounts", t.accounts().size()));
        return t;
    }

    @Transactional(readOnly = true)
    public Update pending(UUID clientId) {
        clients.find(clientId);
        return jdbc.query("select template_code, version_no from client_charts where client_id = ?", (rs, i) -> Map.entry(rs.getString(1), rs.getInt(2)), clientId).stream().findFirst().map(e -> {
            Template t = find(e.getKey(), null);
            List<LedgerAccount> now = accounts.findByClientIdOrderByCodeAsc(clientId);
            Set<String> have = now.stream().map(LedgerAccount::getTemplateCode).collect(Collectors.toSet());
            Set<String> codes = now.stream().map(LedgerAccount::getCode).collect(Collectors.toSet());
            // Only what a newer version brought in: a ledger the client's books never had from the old version is not offered again.
            Set<String> old = t.version() == e.getValue() ? null : find(e.getKey(), e.getValue()).accounts().stream().map(TemplateAccount::systemCode).collect(Collectors.toSet());
            List<TemplateAccount> missing = old == null ? List.of() : t.accounts().stream().filter(a -> !have.contains(a.systemCode()) && !old.contains(a.systemCode()) && !codes.contains(a.code())).toList();
            return new Update(t.code(), t.name(), e.getValue(), t.version(), missing);
        }).orElse(null);
    }

    /** Adds what is new. Existing ledgers are never renamed, moved or removed. */
    @Transactional
    public Update bringUpToDate(UUID clientId) {
        clients.findOpen(clientId);
        Update u = pending(clientId);
        if (u == null || u.appliedVersion() == u.latestVersion()) throw ApiException.conflict("NOTHING_TO_ADD", "This client's chart is already on the latest version");
        Template t = find(u.template(), null);
        Map<String, UUID> bySystem = new HashMap<>();
        accounts.findByClientIdOrderByCodeAsc(clientId).stream().filter(a -> a.getTemplateCode() != null && a.isGroup()).forEach(a -> bySystem.put(a.getTemplateCode(), a.getId()));
        Map<String, UUID> parents = new HashMap<>();
        t.accounts().forEach(a -> {
            if (bySystem.containsKey(a.systemCode())) parents.put(a.code(), bySystem.get(a.systemCode()));
        });
        Set<String> wanted = u.missing().stream().map(TemplateAccount::code).collect(Collectors.toSet());
        add(clientId, check(t.accounts()).stream().filter(a -> wanted.contains(a.code())).toList(), parents);
        remember(clientId, t);
        audit.record("COA_TEMPLATE_UPDATED", "CLIENT", clientId, clientId, Map.of("template", t.code(), "version", t.version(), "added", u.missing().size()));
        return pending(clientId);
    }

    private void add(UUID clientId, List<TemplateAccount> list, Map<String, UUID> ids) {
        for (TemplateAccount t : list) {
            LedgerAccount a = new LedgerAccount(clientId, t.code(), t.name(), AccountType.valueOf(t.type()), t.group(), t.systemCode());
            a.setSubtype(t.subtype());
            a.setCashFlowCategory(LedgerAccount.defaultCashFlowCategory(a.getAccountType(), t.subtype(), a.getTemplateCode(), t.group()));
            if (t.parent() != null) a.setParentId(ids.get(t.parent()));
            accounts.save(a);
            ids.put(t.code(), a.getId());
        }
        accounts.flush();
    }

    private void remember(UUID clientId, Template t) {
        jdbc.update("insert into client_charts (client_id, organisation_id, template_code, version_no, applied_by) values (?,?,?,?,?) on conflict (client_id) do update set template_code=excluded.template_code, version_no=excluded.version_no, applied_by=excluded.applied_by, applied_at=now()",
                clientId, Organisations.current(), t.code(), t.version(), CurrentUser.require().id());
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    @RestController
    @RequestMapping("/api/v1/accounting")
    @PreAuthorize("hasAuthority('ACCOUNTING_READ')")
    public static class Controller {
        private final ChartTemplateService service;

        public Controller(ChartTemplateService service) {
            this.service = service;
        }

        @GetMapping("/chart-templates")
        public List<Summary> list() {
            return service.list();
        }

        @GetMapping("/chart-templates/{code}")
        public Template get(@PathVariable String code, @RequestParam(required = false) Integer version) {
            return service.find(code, version);
        }

        @PostMapping("/chart-templates")
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('ACCOUNTING_APPROVE')")
        public Template create(@Valid @RequestBody TemplateRequest r) {
            return service.create(r);
        }

        @PutMapping("/chart-templates/{code}")
        @PreAuthorize("hasAuthority('ACCOUNTING_APPROVE')")
        public Template update(@PathVariable String code, @Valid @RequestBody TemplateRequest r) {
            return service.update(code, r);
        }

        @DeleteMapping("/chart-templates/{code}")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('ACCOUNTING_APPROVE')")
        public void retire(@PathVariable String code) {
            service.retire(code, true);
        }

        @PostMapping("/chart-templates/{code}/restore")
        @PreAuthorize("hasAuthority('ACCOUNTING_APPROVE')")
        public Template restore(@PathVariable String code) {
            service.retire(code, false);
            return service.find(code, null);
        }

        /** Null when the client's chart did not come from a template. */
        @GetMapping("/chart-of-accounts/update")
        public Map<String, Update> pending(@RequestParam UUID clientId) {
            Map<String, Update> out = new HashMap<>();
            out.put("update", service.pending(clientId));
            return out;
        }

        @PostMapping("/chart-of-accounts/update")
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        public Update bringUpToDate(@Valid @RequestBody ApplyRequest r) {
            return service.bringUpToDate(r.clientId());
        }
    }
}
