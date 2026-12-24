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

function readStatus() {
	return svc('status').then(function (res) {
		var out = ((res && (res.stdout || '')) + '').trim();
		/* status 输出可能为 "inactive"/"running"，或带 \n 的多行；统一判断 */
		return { running: /(^|\n)\s*running\s*(\n|$)/i.test(out) && !/inactive/i.test(out), raw: out || '(no output)' };
	}).catch(function () {
		return { running: false, raw: _('读取失败（可能需要重新登录 LuCI 以刷新权限）') };
	});
}

return view.extend({
	load: function () {
		return Promise.all([
			readStatus(),
			L.resolveDefault(fs.read('/etc/f50-gateway/token'), ''),
			uci.load('f50-gateway')
		]);
	},

	handleAction: function (action, ev) {
		var self = this;
		return svc(action).then(function () {
			ui.addNotification(null, E('p', {}, _('已执行') + ': ' + action), 'info');
			window.setTimeout(function () {
				readStatus().then(function (st) { self.updateStatus(st); });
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
		var st = res[0] || { running: false, raw: '' };
		var token = (res[1] || '').trim();
		var port = uci.get('f50-gateway', 'main', 'port') || '9470';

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
			return readStatus().then(function (s) { self.updateStatus(s); });
		}, this), 5);

		return body;
	},

	handleSaveApply: null,
	handleSave: null,
	handleReset: null
});
