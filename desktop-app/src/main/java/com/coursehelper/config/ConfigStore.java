package com.coursehelper.config;

import com.coursehelper.model.AppConfig;
import com.coursehelper.model.SiteRule;
import com.coursehelper.model.PageFlow;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地 JSON 配置与站点规则持久化管理。
 * 存储位置：用户主目录下的 .video-course-assistant/
 */
public class ConfigStore {
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Path dataDir;
    private final Path configFile;
    private final Path rulesFile;
    private final String pairingKey;
    private final ObjectMapper mapper;

    private AppConfig config = new AppConfig();
    private final Map<String, SiteRule> rulesByHost = new ConcurrentHashMap<>();
    private final Map<String, PageFlow> flows = new ConcurrentHashMap<>();
    private boolean flowReadError;

    public ConfigStore() {
        this.dataDir = Paths.get(System.getProperty("user.home"), ".video-course-assistant");
        this.configFile = dataDir.resolve("config.json");
        this.rulesFile = dataDir.resolve("rules.json");
        this.mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        loadAll();
        pairingKey = loadPairingKey();
    }

    private void loadAll() {
        Path file = dataDir.resolve("flows.json");
        if (Files.exists(file)) {
            try {
                for (PageFlow flow : mapper.readValue(file.toFile(), PageFlow[].class)) flows.put(flow.page(), flow);
            } catch (IOException | RuntimeException ex) {
                flows.clear();
                flowReadError = true;
            }
        }
        try {
            if (Files.exists(configFile)) {
                AppConfig loaded = mapper.readValue(configFile.toFile(), AppConfig.class);
                if (loaded != null) config = loaded;
            } else {
                config = new AppConfig();
                saveConfig();
            }
        } catch (IOException e) {
            System.err.println("读取设置失败: " + e.getMessage());
        }

        try {
            if (Files.exists(rulesFile)) {
                List<SiteRule> list = mapper.readValue(rulesFile.toFile(), new TypeReference<>() {});
                if (list == null) return;
                for (SiteRule rule : list) {
                    if (rule != null && rule.getHost() != null && !rule.getHost().isBlank()) {
                        rulesByHost.put(rule.getHost().toLowerCase(), rule);
                    }
                }
            }
        } catch (IOException e) {
            System.err.println("读取站点规则失败: " + e.getMessage());
        }
    }

    private String loadPairingKey() {
        Path keyFile = dataDir.resolve("pairing.key");
        try {
            Files.createDirectories(dataDir);
            if (Files.notExists(keyFile)) {
                byte[] secret = new byte[32];
                new SecureRandom().nextBytes(secret);
                try {
                    Files.writeString(keyFile, HexFormat.of().formatHex(secret), StandardOpenOption.CREATE_NEW);
                } catch (FileAlreadyExistsException ignored) {
                    // 另一个实例已经创建了配对密钥。
                }
            }
            String key = Files.readString(keyFile).strip();
            if (key.matches("[0-9a-f]{64}")) return key;
            throw new IOException("配对密钥格式无效");
        } catch (IOException e) {
            throw new IllegalStateException("无法读取或创建配对密钥: " + keyFile, e);
        }
    }

    public String getPairingKey() {
        return pairingKey;
    }

    public synchronized AppConfig getConfig() {
        return config;
    }

    public synchronized void updateConfig(AppConfig newConfig) {
        this.config = newConfig;
        saveConfig();
    }

    public synchronized void saveConfig() {
        try {
            Files.createDirectories(dataDir);
            mapper.writeValue(configFile.toFile(), config);
        } catch (IOException e) {
            throw new RuntimeException("保存配置失败: " + e.getMessage(), e);
        }
    }

    public List<SiteRule> getAllRules() {
        return new ArrayList<>(rulesByHost.values());
    }

    public List<String> flowPages() { return flows.keySet().stream().sorted().toList(); }

    public PageFlow flowFor(String url) {
        try { return flows.get(PageFlow.scope(url)); }
        catch (IllegalArgumentException ex) { return null; }
    }

    public synchronized void updateFlow(String page, PageFlow flow) throws IOException {
        if (flowReadError) throw new IOException("flows.json 无法读取，请先检查原文件");
        var updated = new java.util.TreeMap<>(flows);
        if (flow == null) updated.remove(page);
        else updated.put(flow.page(), flow);
        Path tmp = Files.createTempFile(dataDir, "flows", ".tmp");
        try {
            mapper.writeValue(tmp.toFile(), updated.values());
            Files.move(tmp, dataDir.resolve("flows.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            if (flow == null) flows.remove(page);
            else flows.put(flow.page(), flow);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public Optional<SiteRule> getRule(String host) {
        if (host == null || host.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(rulesByHost.get(host.toLowerCase()));
    }

    public synchronized SiteRule saveOrUpdateRule(SiteRule rule) {
        if (rule.getHost() == null || rule.getHost().isBlank()) {
            throw new IllegalArgumentException("host 不能为空");
        }
        String key = rule.getHost().toLowerCase();
        rule.setHost(key);
        rule.setUpdatedAt(LocalDateTime.now().format(TS_FORMAT));
        rulesByHost.put(key, rule);
        persistRules();
        return rule;
    }

    public synchronized SiteRule mergeAiRule(SiteRule proposal) {
        SiteRule existing = getRule(proposal.getHost()).orElse(null);
        if (existing != null) proposal.setVideoEntrySelector(existing.getVideoEntrySelector());
        if (existing != null && "manual".equals(existing.getSource())) {
            proposal.setVideoSelector(preferSaved(existing.getVideoSelector(), proposal.getVideoSelector()));
            proposal.setCatalogItemSelector(preferSaved(existing.getCatalogItemSelector(), proposal.getCatalogItemSelector()));
            proposal.setActiveItemSelector(preferSaved(existing.getActiveItemSelector(), proposal.getActiveItemSelector()));
            proposal.setNextButtonSelector(preferSaved(existing.getNextButtonSelector(), proposal.getNextButtonSelector()));
            proposal.setQuizModalSelector(preferSaved(existing.getQuizModalSelector(), proposal.getQuizModalSelector()));
            proposal.setSource("manual");
        } else if (existing != null) {
            proposal.setVideoSelector(preferSaved(proposal.getVideoSelector(), existing.getVideoSelector()));
            proposal.setCatalogItemSelector(preferSaved(proposal.getCatalogItemSelector(), existing.getCatalogItemSelector()));
            proposal.setActiveItemSelector(preferSaved(proposal.getActiveItemSelector(), existing.getActiveItemSelector()));
            proposal.setNextButtonSelector(preferSaved(proposal.getNextButtonSelector(), existing.getNextButtonSelector()));
            proposal.setQuizModalSelector(preferSaved(proposal.getQuizModalSelector(), existing.getQuizModalSelector()));
        }
        return saveOrUpdateRule(proposal);
    }

    private String preferSaved(String preferred, String fallback) {
        return preferred == null || preferred.isBlank() ? fallback : preferred;
    }

    public synchronized void deleteRule(String host) {
        if (host == null) {
            return;
        }
        rulesByHost.remove(host.toLowerCase());
        persistRules();
    }

    private void persistRules() {
        try {
            Files.createDirectories(dataDir);
            mapper.writeValue(rulesFile.toFile(), new ArrayList<>(rulesByHost.values()));
        } catch (IOException e) {
            throw new RuntimeException("保存站点规则失败: " + e.getMessage(), e);
        }
    }

    public Path getDataDir() {
        return dataDir;
    }
}
