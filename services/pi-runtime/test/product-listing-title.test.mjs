import {test} from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import {requestChatCompletion} from '../src/chat-completion-transport.js';
import {generateListingTitle, listingTitleDiagnostic, listingTitleFailure} from '../src/product-listing-title.js';
const input={originalTitle:'Misleading phone title that must not reach the model',category:'Women > T-shirts',
  description:'Cotton knit tee',attributes:{'Neckline':'Others'},skuOptions:[{Color:'Black'}]};
const images=[{role:'MAIN',mimeType:'image/png',data:'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jL1sAAAAASUVORK5CYII='}];
for(const id of ['gpt-5.5','grok-4.6','deepseek-chat']){
  test(`real pi SDK generates a structured ${id} title without tools or retries`,async()=>{
    let payload,calls=0;
    const server=http.createServer(async(req,res)=>{
      calls++; let text='';for await(const chunk of req)text+=chunk;payload=JSON.parse(text);
      res.writeHead(200,{'Content-Type':'text/event-stream'});
      res.end(`data: ${JSON.stringify({choices:[{index:0,delta:{content:'{"title":"Women Cotton Short Sleeve Casual T-shirt"}'},finish_reason:null}]})}\n\n`
        +`data: ${JSON.stringify({choices:[{index:0,delta:{},finish_reason:'stop'}]})}\n\n`+'data: [DONE]\n\n');
    });
    await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
    try{
      const result=await generateListingTitle({input,images,model:{modelId:id,apiKey:'fixture-secret',apiFormat:'OPENAI_COMPATIBLE',baseUrl:`http://127.0.0.1:${server.address().port}/v1`}});
      assert.equal(result.title,'Women Cotton Short Sleeve Casual T-shirt');assert.equal(calls,1);
      assert.equal(payload.model,id);assert.equal(payload.tools,undefined);
      assert.ok(payload.messages[0].content.includes('Do not invent stretch'));
      const user=payload.messages.find(message=>message.role==='user');
      assert.equal(user.content.filter(block=>block.type==='image_url').length,1);
      assert.equal(user.content.find(block=>block.type==='image_url').image_url.url,`data:image/png;base64,${images[0].data}`);
      const facts=JSON.parse(user.content.find(block=>block.type==='text').text);
      assert.equal(facts.originalTitle,undefined);
      assert.equal(facts.description,'Cotton knit tee');
      assert.deepEqual(facts.imageEvidence,[{image:1,role:'MAIN'}]);
      assert.ok(!JSON.stringify(payload).includes('Misleading phone title'));
      assert.equal(payload[id==='gpt-5.5'?'max_completion_tokens':'max_tokens'],1500);
    }finally{await new Promise(resolve=>server.close(resolve));}
  });
}
test('truncated, tool and invalid title results cannot be presented as successful',async()=>{
  for(const [delta,finish] of [
    [{content:'{"title":"Women Cotton T-shirt"}'},'length'],
    [{tool_calls:[{index:0,id:'forbidden',type:'function',function:{name:'send',arguments:'{}'}}]},'tool_calls'],
    [{content:'{"title":"<b>Women Cotton T-shirt</b>"}'},'stop'],
  ]){
    let calls=0;
    const server=http.createServer((req,res)=>{
      calls++;req.resume();res.writeHead(200,{'Content-Type':'text/event-stream'});
      res.end(`data: ${JSON.stringify({choices:[{index:0,delta,finish_reason:null}]})}\n\n`
        +`data: ${JSON.stringify({choices:[{index:0,delta:{},finish_reason:finish}]})}\n\n`+'data: [DONE]\n\n');
    });
    await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
    try{
      await assert.rejects(generateListingTitle({input,images,model:{modelId:'deepseek-chat',baseUrl:`http://127.0.0.1:${server.address().port}/v1`,apiKey:'fixture',apiFormat:'OPENAI_COMPATIBLE'}}));
      assert.equal(calls,1);
    }finally{await new Promise(resolve=>server.close(resolve));}
  }
});
test('missing, invalid and oversized pictures are rejected before any model call',async()=>{
  for(const photos of [undefined,[],[{...images[0],data:'not base64'}],Array(5).fill(images[0]),
    [{...images[0],data:'a'.repeat(6*1024*1024)}]]){
    await assert.rejects(generateListingTitle({input,images:photos,model:{}}), {failureCode:"TITLE_INVALID_INPUT"});
  }
});

async function driverFixture(t, rejectOrComplete) {
  const calls = [];
  const server = http.createServer(async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    const payload = JSON.parse(raw);
    calls.push(payload);
    const [status, response] = rejectOrComplete(payload);
    const sse = typeof response === "string";
    res.writeHead(status, {"Content-Type":sse ? "text/event-stream" : "application/json"});
    res.end(sse ? response : JSON.stringify(response));
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  t.after(() => new Promise(resolve => server.close(resolve)));
  return {calls, config: {modelId:"first", apiKey:"fixture-secret", apiFormat:"OPENAI_COMPATIBLE",
    baseUrl:`http://127.0.0.1:${server.address().port}/v1`}};
}

const successfulTitle = {choices:[{finish_reason:"stop", message:{content:'{"title":"Women Floral Short Sleeve T-shirt"}'}}]};

test("a configured standby driver receives exactly the same title evidence before marketplace creation", async t => {
  const {config, calls} = await driverFixture(t, req => req.model === "first"
    ? [503, {error:{message:"private upstream diagnostics"}}] : [200, successfulTitle]);
  const gallery = [{...images[0],role:"GALLERY"}, images[0]];
  const fallback = {...config,modelId:"standby"};
  const result = await generateListingTitle({input, images:gallery, model:{...config,fallbackModels:[fallback]}});
  assert.equal(result.title,"Women Floral Short Sleeve T-shirt");
  assert.deepEqual(calls.map(c=>c.model),["first","standby"]);
  assert.deepEqual(calls[0].messages,calls[1].messages);
  assert.equal(calls[1].messages[1].content.filter(p=>p.type==="image_url").length,2);
  assert.deepEqual(JSON.parse(calls[1].messages[1].content[0].text).imageEvidence,
    [{image:1,role:"MAIN"},{image:2,role:"GALLERY"}]);
  assert.ok(calls.every(c=>c.tools===undefined));
});

test("rate limits, credentials and incompatible drivers return safe actionable title codes", async t => {
  for (const [status, vendorCode, code, http] of [
    [429, "rate_limit", "TITLE_RATE_LIMITED", 429],
    [401, "invalid_api_key", "TITLE_MODEL_AUTHENTICATION", 409],
    [400, "model_not_found", "TITLE_MODEL_CONFIGURATION", 409],
    [400, "vision not supported", "TITLE_VISION_UNSUPPORTED", 409],
    [408, "timeout", "TITLE_TIMEOUT", 504],
    [504, "gateway_timeout", "TITLE_TIMEOUT", 504],
    [413, "entity_too_large", "TITLE_INVALID_INPUT", 422],
    [404, "route_missing", "TITLE_MODEL_CONFIGURATION", 409],
    [503, "internal_error", "TITLE_SERVICE_UNAVAILABLE", 503]
  ]) {
    const {config,calls} = await driverFixture(t, () => [status,{error:{code:vendorCode,message:"sensitive-vendor-text"}}]);
    await assert.rejects(generateListingTitle({input,images,model:config}), error => {
      const safe = listingTitleFailure(error);
      assert.equal(safe.status, http);
      assert.equal(safe.payload.failureCode, code);
      assert.equal(safe.payload.retryable, http === 429 || http >= 500);
      assert.doesNotMatch(JSON.stringify(safe), /sensitive-vendor-text|fixture-secret/);
      return true;
    });
    assert.equal(calls.length, 1);
  }
});

test("explicit content refusals and invalid output cannot switch to a different driver", async t => {
  for (const [status, response, code] of [
    [403,{error:{code:"content_policy_violation",message:"private-reason"}},"TITLE_CONTENT_REJECTED"],
    [200,{choices:[{finish_reason:"content_filter",message:{content:""}}]},"TITLE_CONTENT_REJECTED"],
    [200,{choices:[{finish_reason:"stop",message:{content:"",refusal:"private-reason"}}]},"TITLE_CONTENT_REJECTED"],
    [200,{choices:[{finish_reason:"stop",message:{content:'{"title":{"not":"a string"}}'}}]},"TITLE_INVALID_RESULT"],
    [200,{choices:[{finish_reason:"tool_calls",message:{content:null,tool_calls:[]}}]},"TITLE_INVALID_RESULT"]
  ]) {
    const {config,calls} = await driverFixture(t, () => [status,response]);
    await assert.rejects(generateListingTitle({input,images,model:{...config,fallbackModels:[{...config,modelId:"standby"}]}}), err => {
      const safe = listingTitleFailure(err);
      assert.equal(safe.status,422);
      assert.equal(safe.payload.failureCode,code);
      assert.equal(safe.payload.retryable,false);
      assert.doesNotMatch(safe.payload.message,/private-reason/);
      return true;
    });
    assert.deepEqual(calls.map(c=>c.model),["first"]);
  }
});

test("an already cancelled title request never contacts the model", async t => {
  const {config, calls} = await driverFixture(t, () => [200, successfulTitle]);
  await assert.rejects(generateListingTitle({input,images,model:config}, {signal:AbortSignal.abort()}), err => {
    assert.equal(listingTitleFailure(err).payload.failureCode, "TITLE_TIMEOUT");
    return true;
  });
  assert.equal(calls.length, 0);
});

test("a title's token parameters do not change another caller's first request", async t => {
  const {config, calls} = await driverFixture(t, () => [200, successfulTitle]);
  const driver = {...config,modelId:"gpt-6.1-sol"};
  await generateListingTitle({input,images,model:driver});
  await requestChatCompletion({config:driver,apiKey:driver.apiKey,messages:[],maxTokens:6500,reasoningEffort:"low"});
  assert.equal(calls.length, 2);
  assert.equal(calls[0].max_completion_tokens, 1500);
  assert.equal(calls[1].max_tokens, 6500);
  assert.equal(calls[1].max_completion_tokens, undefined);
});

const frame = (delta, finish = null) => `data: ${JSON.stringify({choices:[{delta,finish_reason:finish}]})}\n\n`;

test("discard a private partial title on interruption and return only the complete standby title", async t => {
  for (const broken of [frame({content:'{"title":"private partial'}), frame({content:""},"stop")]) {
    const {config,calls} = await driverFixture(t, req => req.model === "first"
      ? [200,broken] : [200,successfulTitle]);
    const result = await generateListingTitle({input,images,model:{...config,fallbackModels:[{...config,modelId:"standby"}]}});
    assert.equal(result.title,"Women Floral Short Sleeve T-shirt");
    assert.deepEqual(calls.map(c=>c.model),["first","standby"]);
    assert.deepEqual(calls[0].messages,calls[1].messages);
  }
});

test("incomplete SSE framing cannot mask an explicit rejection or invalid output and trigger another route", async t => {
  for (const [broken,code] of [
    [frame({content:"x"},"content_filter"),"TITLE_CONTENT_REJECTED"],
    [frame({content:"x"})+frame({refusal:"sensitive-vendor-text"}),"TITLE_CONTENT_REJECTED"],
    [frame({content:[{type:"refusal",refusal:"sensitive-vendor-text"}]}),"TITLE_CONTENT_REJECTED"],
    [{choices:[{message:{content:[{type:"refusal",refusal:"private"}]},finish_reason:"stop"}]},"TITLE_CONTENT_REJECTED"],
    [frame({content:"x"},"length"),"TITLE_INVALID_RESULT"],
    [frame({content:"x"},"vendor-secret-reason"),"TITLE_INVALID_RESULT"],
    [frame({function_call:{arguments:"{}"}}),"TITLE_INVALID_RESULT"],
    [frame({content:"x".repeat(8001)}),"TITLE_INVALID_RESULT"],
    [frame({content:"x"})+"data: oops\n\n","TITLE_INVALID_RESULT"],
    [{error:{code:"content_policy_violation",message:"private rejection"}},"TITLE_CONTENT_REJECTED"]
  ]) {
    const {config,calls} = await driverFixture(t, req => req.model === "first" ? [200,broken] : [200,successfulTitle]);
    await assert.rejects(generateListingTitle({input,images,model:{...config,fallbackModels:[{...config,modelId:"standby"}]}}), err => {
      assert.equal(listingTitleFailure(err).payload.failureCode,code);
      return true;
    });
    assert.equal(calls.length,1);
  }
});

test("failed title diagnostics distinguish upstream errors, missing finish, empty and truncated responses", async t => {
  for (const [response, expected] of [
    [[502,{error:{message:"private-vendor-body"}}], {transportCode:"CHAT_UPSTREAM_FAILED",upstreamStatus:502}],
    [[200,frame({content:"secret"})],{transportCode:"CHAT_INCOMPLETE_RESPONSE",finishReason:"missing",replyCharacters:6}],
    [[200,frame({content:""},"stop")], {transportCode:"CHAT_EMPTY_RESPONSE",finishReason:"stop",replyCharacters:0}],
    [[200,frame({content:"cut"},"length")], {transportCode:"CHAT_OUTPUT_TRUNCATED",finishReason:"length",replyCharacters:3}],
    [[200,frame({content:"cut"},"private-vendor-reason")], {transportCode:"CHAT_INVALID_RESPONSE",replyCharacters:3}],
    [[200,{choices:[{message:{content:"oops"},finish_reason:"stop"}]}],{finishReason:"stop",replyCharacters:4}]
  ]) {
    const {config,calls} = await driverFixture(t, () => response);
    await assert.rejects(generateListingTitle({input,images,model:config}), error => {
      assert.deepEqual(listingTitleDiagnostic(error),expected);
      assert.equal(listingTitleFailure(error).payload.upstreamStatus,undefined);
      return true;
    });
    assert.equal(calls.length,1);
  }
  assert.deepEqual(listingTitleDiagnostic({failureCode:"private-provider-key", upstreamStatus:700,
    streamSummary:{finishReason:"private-finish",replyCharacters:"private-count"},message:"private-vendor-body"}),{});
});
