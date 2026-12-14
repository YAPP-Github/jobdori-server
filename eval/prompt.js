import fs from 'node:fs/promises';

const prompts = JSON.parse(await fs.readFile(new URL('./prompts.json', import.meta.url), 'utf8'));

export function findPrompt(type) {
  const prompt = prompts.find((item) => item.type === type);
  if (!prompt) throw new Error(`Unknown PROMPT_TYPE: ${type}`);
  return prompt;
}

export default async function buildPrompt({ vars }) {
  const type = process.env.PROMPT_TYPE;
  const prompt = findPrompt(type);
  const parameters = JSON.parse(process.env.MODEL_PARAMETERS);
  const config = {
    // promptfoo는 max_tokens가 없으면 1024를 넣는다. 0이면 필드를 아예 보내지 않는다.
    max_tokens: 0,
    // 운영과 같은 본문을 보내려고 passthrough를 쓴다. promptfoo는 temperature 0과
    // 모르는 모델의 reasoning_effort를 body에서 떨어뜨린다.
    passthrough: {
      temperature: parameters.temperature,
      max_completion_tokens: parameters.maxTokens,
      reasoning_effort: parameters.reasoningEffort,
    },
  };
  if (prompt.json_schema) {
    config.response_format = {
      type: 'json_schema',
      json_schema: { name: `${type.toLowerCase()}_result`, strict: true, schema: prompt.json_schema },
    };
  }
  return {
    prompt: [
      { role: 'system', content: prompt.system_prompt },
      { role: 'user', content: String(vars.input ?? '') },
    ],
    config,
  };
}
