# A2A-T LLM usage integration

This optional module wraps an A2A-T `LLMClient` and records input/output token metrics from each successful provider response. It can be passed to the existing A2A-T client and server builders through `llmClient(...)`.

```java
LLMClient instrumented = new ObservedLlmClient(
    providerClient, sdk.observe(), "openai", "chat", "text", "diagnosis-agent", "model-name");
var builder = DefaultA2ATClientBuilder.builder().envPath(envPath).config(config).llmClient(instrumented);
```

The provider, operation, modality, and optional requested model must describe the actual configured client. The adapter does not infer a provider, model, or token count. If response metadata contains `usagePresent`, it distinguishes explicitly reported zeroes from missing usage. Older A2A-T OpenAI clients return both counts as zero when provider usage is absent, so an all-zero response without that flag is treated as unknown and is not recorded. If just one non-negative count is present, only that direction is recorded.

Exceptions from the underlying LLM client propagate unchanged. The adapter does not create an LLM span or record prompt/response bodies. Do not retain existing manual token metric recording around the same client, or the measurements will be counted twice. The optional usage listener is for associating the same counts with application-specific data and is not needed for metric export.

This is an independent Maven module. Install the root SDK first, then run `mvn -B -ntp clean verify` in this directory.
