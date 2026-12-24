'use strict';
'require view';
'require rpc';
'require poll';
'require uci';
'require fs';
'require ui';
'require dom';

/* 状态与控制不走 rc/ubus 服务列表（rpcd 的 rc list 不包含该脚本），
   直接通过 rpcd file.exec 调用 /etc/init.d/f50-gateway，ACL 已按命令粒度放行 */
var execSvc = rpc.declare({
	object: 'file',
	method: 'exec',
	params: [ 'command', 'params', 'env' ],
	expect: { '': {} }
});

function svc(action) {
	return execSvc('/etc/init.d/f50-gateway', [action], {});
}

function readStatus(token, port) {
	var execInfo = '';
	return svc('status').then(function (res) {
		if (!res || typeof res.stdout === 'undefined')
			execInfo = 'exec 响应异常: ' + JSON.stringify(res) + '（若为权限问题请退出 LuCI 重新登录）';
		else {
			var out = ((res.stdout) || '').trim();
			var code = (typeof res.code === 'number') ? res.code : '?';
			var errout = ((res.stderr) || '').trim();
			execInfo = 'exec code=' + code + ' out="' + out + '"' + (errout ? ' err="' + errout + '"' : '');
		}
		var running = /running/i.test(execInfo) && !/inactive/i.test(execInfo);
		return { running: running, health: null, raw: execInfo };
	}).catch(function (e) {
		execInfo = _('exec 失败') + ': ' + (e && e.message ? e.message : '?');
		return { running: false, health: null, raw: execInfo };
	}).then(function (st) {
		/* 双通道：直接问网关 /api/health（不依赖任何 ACL） */
		if (!token)
			return Object.assign(st, { raw: st.raw + '\n' + _('令牌读取失败——请退出 LuCI 重新登录以刷新权限') });
		return fetch('http://192.168.77.1:' + port + '/api/health', {
			headers: { 'Authorization': 'Bearer ' + token }
		}).then(function (r) {
			return r.json().then(function (j) {
				var ok = !!(j && j.ok);
				return Object.assign(st, {
					running: st.running || ok,
					health: ok,
					raw: st.raw + '\n' + _('网关健康检查') + ': ' + (ok ? 'ok' : JSON.stringify(j))
				});
			});
		}).catch(function (e) {
			return Object.assign(st, {
				health: false,
				raw: st.raw + '\n' + _('网关健康检查失败') + ': ' + (e && e.message ? e.message : '?')
			});
		});
	});
}

return view.extend({
	load: function () {
		return Promise.all([
			readStatus(null, '9470'),
			L.resolveDefault(fs.read('/etc/f50-gateway/token'), ''),
			uci.load('f50-gateway')
		]).then(function (res) {
			/* 令牌与端口就绪后再做一次完整状态读取（含健康检查） */
			var token = (res[1] || '').trim();
			var port = res[2] && uci.get('f50-gateway', 'main', 'port') || '9470';
			return readStatus(token, port).then(function (st) {
				return { st: st, token: token, port: port };
			});
		});
	},

	handleAction: function (action, ev) {
		var self = this;
		var cfg = this._cfg || {};
		return svc(action).then(function () {
			ui.addNotification(null, E('p', {}, _('已执行') + ': ' + action), 'info');
			window.setTimeout(function () {
				readStatus(cfg.token, cfg.port).then(function (st) { self.updateStatus(st); });
			}, 1200);
		}).catch(function (e) {
			ui.addNotification(null, E('p', {}, _('指令执行失败') + ': ' + (e && e.message ? e.message : action)), 'error');
		});
	},

	updateStatus: function (st) {
		var node = document.getElementById('f50gw-state');
		if (node) {
			dom.content(node, [
				st.running
					? E('span', { 'style': 'color:green; font-weight:bold' }, _('运行中'))
					: E('span', { 'style': 'color:red; font-weight:bold' }, _('未运行')),
				E('div', { 'style': 'font-size:80%; color:#888; margin-top:4px; font-family:monospace' }, st.raw)
			]);
		}
	},

	render: function (res) {
		var self = this;
		var st = (res && res.st) || { running: false, raw: '' };
		var token = (res && res.token) || '';
		var port = (res && res.port) || '9470';
		this._cfg = { token: token, port: port };

		var statusCell = E('td', { 'id': 'f50gw-state' });
		var table = E('table', { 'class': 'table' }, [
			E('tr', { 'class': 'tr' }, [ E('td', { 'class': 'td' }, _('服务状态')), statusCell ]),
			E('tr', { 'class': 'tr' }, [ E('td', { 'class': 'td' }, _('监听端口')), E('td', { 'class': 'td' }, port) ]),
			E('tr', { 'class': 'tr' }, [ E('td', { 'class': 'td' }, _('局域网地址')), E('td', { 'class': 'td' }, 'http://192.168.77.1:' + port) ]),
			E('tr', { 'class': 'tr' }, [ E('td', { 'class': 'td' }, _('说明')), E('td', { 'class': 'td' }, _('为手机 App 提供短信 / 取件码 / 通话 / 蓝牙 / 监控的 REST + WebSocket 接口；短信推送、黑名单、来电拒接均在设备侧自动完成')) ])
		]);

		var tokenBox = E('div', { 'class': 'cbi-value' }, [
			E('label', { 'class': 'cbi-value-title' }, _('App 访问令牌')),
			E('div', { 'class': 'cbi-value-field' }, [
				E('textarea', {
					'readonly': 'readonly',
					'rows': '2',
					'style': 'width:100%; font-family:monospace; word-break:break-all',
					'id': 'f50gw-token'
				}, token || _('（未生成）')),
				E('div', { 'class': 'controls' }, [
					E('button', {
						'class': 'btn cbi-button',
						'click': ui.createHandlerFn(this, function () {
							var t = document.getElementById('f50gw-token');
							if (t && navigator.clipboard) {
								navigator.clipboard.writeText(t.value);
								ui.addNotification(null, E('p', {}, _('令牌已复制到剪贴板')), 'info');
							}
						})
					}, _('复制令牌'))
				])
			])
		]);

		var btnBox = E('div', { 'class': 'cbi-page-actions' }, [
			E('button', { 'class': 'btn cbi-button positive', 'click': ui.createHandlerFn(this, 'handleAction', 'restart') }, _('重启服务')),
			E('button', { 'class': 'btn cbi-button negative', 'click': ui.createHandlerFn(this, 'handleAction', 'stop') }, _('停止服务')),
			E('button', { 'class': 'btn cbi-button', 'click': ui.createHandlerFn(this, 'handleAction', 'start') }, _('启动服务'))
		]);

		var body = E([], [
			E('h2', {}, _('F50 Gateway')),
			E('div', { 'class': 'cbi-map' }, [
				E('div', { 'class': 'cbi-section' }, [
					E('div', { 'class': 'cbi-section-descr' }, _('手机 App（f50app）通过此服务连接 F50。令牌用于 App 设置页鉴权。')),
					table
				]),
				E('div', { 'class': 'cbi-section' }, [ tokenBox ]),
				btnBox
			])
		]);

		this.updateStatus(st);

		poll.add(L.bind(function () {
			return readStatus(token, port).then(function (s) { self.updateStatus(s); });
		}, this), 5);

		return body;
	},

	handleSaveApply: null,
	handleSave: null,
	handleReset: null
});
