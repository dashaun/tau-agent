package dev.tau.nativehints;

import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonSerializer;
import dev.tau.agent.AgentLoopService.TurnStep;
import dev.tau.cli.TauCliOptions;
import dev.tau.config.GatewayConfig;
import dev.tau.config.McpProperties;
import dev.tau.config.ModelConfig;
import dev.tau.config.OAuthClientConfig;
import dev.tau.config.SessionProperties;
import dev.tau.config.TauProperties;
import dev.tau.session.FileSessionRepository;
import dev.tau.tools.CodingTools;
import dev.tau.tools.GitTools;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolution;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolutionOutcome;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResource;
import org.springframework.ai.autoconfigure.agents.parser.AgentsMdDocument;
import org.springframework.ai.agent.ResumeState;
import org.springframework.ai.agent.graph.NodeResumeState;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.messages.part.UnknownPart;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.SimpleMetadataReaderFactory;
import org.springframework.util.ClassUtils;

/**
 * Registers GraalVM Native Image reflection and resource hints for Tau's {@code @Tool} methods,
 * structured Java 25 record payloads, configuration properties, AGENTS.md types, and OpenAI Java
 * SDK Jackson-bound chat completion models (whose bundled native-image metadata omits private
 * {@code @JsonAnySetter putAdditionalProperty} methods on most types).
 */
public class TauRuntimeHints implements RuntimeHintsRegistrar {

    private static final String JACKSON_ANNOTATION_PREFIX = "com.fasterxml.jackson.";

    private static final List<String> OPENAI_SDK_CLASS_PATTERNS = List.of(
            "classpath*:com/openai/models/chat/completions/**/*.class",
            "classpath*:com/openai/models/completions/**/*.class",
            "classpath*:com/openai/models/*.class",
            "classpath*:com/openai/core/*.class",
            "classpath*:com/openai/errors/*.class");

    /** MCP protocol records deserialized by the MCP SDK's Jackson mapper. */
    private static final List<String> MCP_SCHEMA_CLASS_PATTERNS = List.of(
            "classpath*:io/modelcontextprotocol/spec/**/*.class");

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        List<Class<?>> reflectionTypes = List.of(
                TurnStep.class,
                ResumeState.class,
                NodeResumeState.class,
                DefaultUsage.class,
                EmptyUsage.class,
                CodingTools.class,
                CodingTools.ReadFileResult.class,
                CodingTools.WriteFileResult.class,
                CodingTools.EditFileResult.class,
                CodingTools.ListFilesResult.class,
                CodingTools.SearchTextResult.class,
                CodingTools.BashResult.class,
                GitTools.class,
                GitTools.GitStatusResult.class,
                GitTools.GitDiffResult.class,
                TauProperties.class,
                SessionProperties.class,
                SessionProperties.CompactionProperties.class,
                GatewayConfig.class,
                OAuthClientConfig.class,
                ModelConfig.class,
                ModelConfig.Provider.class,
                McpProperties.class,
                McpProperties.ServerSpec.class,
                FileSessionRepository.StoredSessionFile.class,
                FileSessionRepository.StoredEvent.class,
                SessionEventCodec.EncodedEvent.class,
                SessionEventCodec.MessageBody.class,
                MessagePart.class,
                TextPart.class,
                ToolCallPart.class,
                ToolResultPart.class,
                ReasoningPart.class,
                MediaPart.class,
                OpaquePayload.class,
                UnknownPart.class,
                AssistantMessage.ToolCall.class,
                ToolResponseMessage.ToolResponse.class,
                AgentsMdDocument.class,
                AgentsMdResource.class,
                AgentsMdResolution.class,
                AgentsMdResolutionOutcome.class);

        for (Class<?> type : reflectionTypes) {
            registerFullReflection(hints, type);
        }

        hints.reflection().registerType(
                TypeReference.of("org.springframework.ai.chat.metadata.NativeUsageSerializer"),
                MemberCategory.INVOKE_DECLARED_CONSTRUCTORS);
        registerJacksonBoundClassHints(hints, classLoader, OPENAI_SDK_CLASS_PATTERNS);
        registerJacksonBoundClassHints(hints, classLoader, MCP_SCHEMA_CLASS_PATTERNS);

        hints.resources().registerPattern("AGENTS.md");
        hints.resources().registerPattern(TauCliOptions.BUILD_INFO_RESOURCE);
    }

    private static void registerJacksonBoundClassHints(
            RuntimeHints hints, ClassLoader classLoader, List<String> patterns) {
        ClassLoader effectiveClassLoader =
                classLoader != null ? classLoader : TauRuntimeHints.class.getClassLoader();
        PathMatchingResourcePatternResolver resolver =
                new PathMatchingResourcePatternResolver(effectiveClassLoader);
        SimpleMetadataReaderFactory metadataReaderFactory =
                new SimpleMetadataReaderFactory(effectiveClassLoader);

        for (String pattern : patterns) {
            Resource[] resources;
            try {
                resources = resolver.getResources(pattern);
            } catch (IOException ex) {
                throw new UncheckedIOException(
                        "Failed to scan classes matching pattern: " + pattern, ex);
            }

            for (Resource resource : resources) {
                if (!resource.isReadable()) {
                    continue;
                }
                Class<?> type = loadClass(resource, metadataReaderFactory, effectiveClassLoader);
                if (type != null && isJacksonReflectionTarget(type)) {
                    registerFullReflection(hints, type);
                }
            }
        }
    }

    private static Class<?> loadClass(
            Resource resource,
            SimpleMetadataReaderFactory metadataReaderFactory,
            ClassLoader classLoader) {
        try {
            MetadataReader reader = metadataReaderFactory.getMetadataReader(resource);
            String className = reader.getClassMetadata().getClassName();
            return ClassUtils.forName(className, classLoader);
        } catch (IOException | ClassNotFoundException | LinkageError ex) {
            return null;
        }
    }

    private static boolean isJacksonReflectionTarget(Class<?> type) {
        if (type.isSynthetic() || type.isAnonymousClass()) {
            return false;
        }
        if (JsonDeserializer.class.isAssignableFrom(type)
                || JsonSerializer.class.isAssignableFrom(type)) {
            return true;
        }
        if (hasJacksonAnnotation(type)) {
            return true;
        }
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            if (hasJacksonAnnotation(constructor)) {
                return true;
            }
        }
        for (Method method : type.getDeclaredMethods()) {
            if ("putAdditionalProperty".equals(method.getName()) || hasJacksonAnnotation(method)) {
                return true;
            }
        }
        for (Field field : type.getDeclaredFields()) {
            if (hasJacksonAnnotation(field)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasJacksonAnnotation(AnnotatedElement element) {
        for (Annotation annotation : element.getDeclaredAnnotations()) {
            if (annotation.annotationType().getName().startsWith(JACKSON_ANNOTATION_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    private static void registerFullReflection(RuntimeHints hints, Class<?> type) {
        hints.reflection().registerType(
                type,
                MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                MemberCategory.INVOKE_DECLARED_METHODS,
                MemberCategory.ACCESS_DECLARED_FIELDS);
    }
}
