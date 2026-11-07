package io.leavesfly.jimi.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.leavesfly.jimi.config.JimiConfig;
import io.leavesfly.jimi.config.info.LLMModelConfig;
import io.leavesfly.jimi.config.info.LLMProviderConfig;
import io.leavesfly.jimi.llm.LLMFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 配置文件为共同来源；只影响之后创建的会话，已打开的会话保留原连接。
 */
@Service
public final class ModelSettingsService {
    private final JimiConfig config;
    private final LLMFactory factory;
    private final ObjectMapper yaml = new ObjectMapper(new YAMLFactory()).findAndRegisterModules();

    public ModelSettingsService(JimiConfig config, LLMFactory factory) {
        this.config = config;
        this.factory = factory;
    }

    public Mono<Void> save(String name, String model, LLMProviderConfig.ProviderType type,
                           String baseUrl, String key, int contextSize) {
        return Mono.fromRunnable(() -> {
            if (name == null || !name.matches("[a-zA-Z0-9._-]{1,80}") || model == null || model.isBlank() || contextSize < 1024)
                throw new IllegalArgumentException("请填写有效的名称、模型 ID 和上下文大小");
            URI uri = URI.create(baseUrl);
            if (!("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme())
                    && ("localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost())))))
                throw new IllegalArgumentException("远程模型必须使用 HTTPS，本地模型可使用 HTTP");
            Path path = Path.of(System.getProperty("user.home"), ".jimi", "config.yml");
            synchronized (config) {
                try (FileLease ignored = FileLease.acquire(path.resolveSibling("config.lock"))) {
                    JimiConfig next = Files.exists(path) ? yaml.readValue(path.toFile(), JimiConfig.class)
                            : yaml.convertValue(config, JimiConfig.class);
                    String provider = "desktop-" + name;
                    String secret = key;
                    if ((secret == null || secret.isBlank()) && next.getProviders().containsKey(provider))
                        secret = next.getProviders().get(provider).getApiKey();
                    next.getProviders().put(provider, LLMProviderConfig.builder().type(type).baseUrl(baseUrl).apiKey(secret).build());
                    next.getModels().put(name, LLMModelConfig.builder().provider(provider).model(model).maxContextSize(contextSize).build());
                    next.setDefaultModel(name);
                    next.validate();
                    Path temp = Files.createTempFile(path.getParent(), "config-", ".tmp");
                    try {
                        yaml.writeValue(temp.toFile(), next);
                        try {
                            Files.setPosixFilePermissions(temp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
                        } catch (UnsupportedOperationException ignoredPermissions) {
                        }
                        Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                    config.setProviders(next.getProviders());
                    config.setModels(next.getModels());
                    config.setDefaultModel(next.getDefaultModel());
                    factory.clearCache();
                } catch (Exception e) {
                    throw new IllegalStateException("配置保存失败，请检查文件权限或配置格式", e);
                }
            }
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }
}
