import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import test from 'node:test';
import vm from 'node:vm';

const source = path => readFileSync(new URL('../../' + path, import.meta.url), 'utf8');

// Exercise the plugin and real snapshot validator without querying a device.
async function usage(params) {
  let response, request;
  const context = vm.createContext({
    exports: {},
    complete(value) { response = value; },
    __operitExpose(name, value) { context[name] = value; },
    Tools: { System: { getAppUsageTime(options) {
      request = context.__operitHostSnapshotJsonObject(options);
      return { entries: [] };
    } } },
  });
  vm.runInContext(source('hosts/web/src/javascript_promises.js'), context);
  vm.runInContext(source('core/crates/plugin/sdk/src/JsExecutionRuntimeBridge.script.js'), context);
  vm.runInContext(stripTypeScriptTypes(source('plugins/packages/buildin/system_tools.ts')), context);
  await context.exports.get_app_usage_time(params);
  return { response, request };
}

test('usage without a package omits the filter and preserves defaults', async () => {
  const { response, request } = await usage({});
  assert.equal(response.success, true, response.message);
  assert.deepEqual({ ...request }, { sinceHours: 24, limit: 10, includeSystemApps: false });
});

test('usage forwards explicit filters', async () => {
  const { request } = await usage({ package_name: 'example.app', since_hours: 6, limit: 3, include_system_apps: true });
  assert.deepEqual({ ...request }, { packageName: 'example.app', sinceHours: 6, limit: 3, includeSystemApps: true });
});

test('invalid usage options identify the field and type before dispatch', async () => {
  const { response, request } = await usage({ limit: NaN });
  assert.equal(request, undefined);
  assert.equal(response.success, false);
  assert.match(response.message, /参数 "limit" 必须是有限数字/);
});

test('Android direct actions dispatch structured JSON through direct_action', async () => {
  const calls = [];
  let response;
  const context = vm.createContext({
    exports: {},
    complete(value) { response = value; },
    __operitExpose(name, value) { context[name] = value; },
    Tools: { System: {} },
  });
  vm.runInContext(source('hosts/web/src/javascript_promises.js'), context);
  vm.runInContext(source('core/crates/plugin/sdk/src/JsExecutionRuntimeBridge.script.js'), context);
  context.toolCall = async (name, params) => {
    calls.push({ name, params });
    return JSON.stringify({
      ok: true,
      packageName: 'com.spotify.music',
      appName: 'Spotify',
      query: '晴天',
      executionMode: 'background_virtual_display',
      audioActive: true,
    });
  };
  vm.runInContext(stripTypeScriptTypes(source('plugins/packages/buildin/system_tools.ts')), context);
  await context.exports.play_media({ query: '晴天', package_name: 'com.spotify.music' });
  assert.equal(response.success, true, response.message);
  assert.match(response.message, /已在后台通过 Spotify 播放「晴天」/);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].name, 'direct_action');
  assert.equal(calls[0].params.action, 'play_media');
  assert.deepEqual(JSON.parse(calls[0].params.params_json), {
    background: true,
    query: '晴天',
    package_name: 'com.spotify.music',
  });
});
