'use strict';
'require view';
'require rpc';
'require poll';
'require uci';
'require fs';
'require ui';
'require dom';

var callRcList = rpc.declare({
	object: 'rc',
	method: 'list',
	expect: { '': {} }
});

var callRcInit = rpc.declare({
	object: 'rc',
	method: 'init',
	params: [ 'name', 'action' ],
	expect: { '': {} }
});

return view.extend({
	load: function () {
		return Promise.all([
			L.resolveDefault(callRcList(), {}),
			L.resolveDefault(fs.read('/etc/f50-gateway/token'), ''),
			uci.load('f50-gateway')
		]);
	},

	handleAction: function (action, ev) {
		var self = this;
		return callRcInit('f50-gateway', action).then(function (ret) {
			ui.addNotification(null,
				E('p', {}, (ret && ret !== 0)
					? _('指令执行失败') + ': ' + action
					: _('已执行') + ': ' + action),
				(ret && ret !== 0) ? 'error' : 'info');
			return Promise.all([L.resolveDefault(callRcList(), {})]).then(function (r) {
				self.updateStatus(r[0] || {});
			});
		});
	},

	updateStatus: function (list) {
		var info = list['f50-gateway'] || {};
		var node = document.getElementById('f50gw-state');
		if (node) {
			var running = !!info.running;
			var enabled = !!info.enabled;
			dom.content(node, [
				running
					? E('span', { 'style': 'color:green; font-weight:bold' }, _('运行中'))
					: E('span', { 'style': 'color:red; font-weight:bold' }, _('未运行')),
				' / ',
				enabled ? _('开机自启已启用') : _('开机自启未启用')
			]);
		}
	},

	render: function (res) {
		var self = this;
		var list = res[0] || {};
		var token = (res[1] || '').trim();
		var port = uci.get('f50-gateway', 'main', 'port') || '9470';
		var info = list['f50-gateway'] || {};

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

		this.updateStatus(list);

		poll.add(L.bind(function () {
			return L.resolveDefault(callRcList(), {}).then(function (l) {
				self.updateStatus(l || {});
			});
		}, this), 5);

		return body;
	},

	handleSaveApply: null,
	handleSave: null,
	handleReset: null
});
