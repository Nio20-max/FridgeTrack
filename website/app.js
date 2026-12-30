/* FridgeTrack Website — standalone vanilla JS (no dependencies, no backend auth) */
(function () {
  'use strict';

  var DEFAULT_HOSTED_API_BASE = '/api/auth';

  function getApiBase(form) {
    var candidate =
      (form && form.getAttribute('data-hosted-api-base')) ||
      window.FRIDGETRACK_HOSTED_API_BASE ||
      DEFAULT_HOSTED_API_BASE;
    return String(candidate).replace(/\/+$/, '');
  }

  function showStatus(message, kind) {
    var box = document.getElementById('auth-status');
    if (!box) return;
    box.hidden = false;
    box.className = 'auth-status' + (kind ? ' is-' + kind : '');
    box.textContent = '';
    var title = document.createElement('strong');
    title.textContent = message;
    box.appendChild(title);
    if (kind === 'error' || kind === 'warn') {
      var detail = document.createElement('span');
      detail.textContent =
        kind === 'error'
          ? 'Der gehostete Authentifizierungsdienst ist nicht erreichbar oder nicht konfiguriert. Für die Selbst-Hosting-Variante ist kein Konto nötig.'
          : 'Bitte fülle alle Pflichtfelder aus.';
      box.appendChild(detail);
    }
  }

  /* ==================== Mobile navigation ==================== */
  var navToggle = document.querySelector('[data-nav-toggle]');
  var siteNav = document.getElementById('site-nav');

  function closeNav() {
    if (!siteNav || !navToggle) return;
    siteNav.classList.remove('is-open');
    navToggle.setAttribute('aria-expanded', 'false');
    navToggle.setAttribute('aria-label', 'Menü öffnen');
  }

  if (navToggle && siteNav) {
    navToggle.addEventListener('click', function () {
      var isOpen = siteNav.classList.toggle('is-open');
      navToggle.setAttribute('aria-expanded', String(isOpen));
      navToggle.setAttribute('aria-label', isOpen ? 'Menü schließen' : 'Menü öffnen');
    });
    siteNav.addEventListener('click', function (event) {
      if (event.target.closest('a, button')) closeNav();
    });
    document.addEventListener('keydown', function (event) {
      if (event.key === 'Escape') closeNav();
    });
  }

  document.querySelectorAll('[data-scroll-to]').forEach(function (btn) {
    btn.addEventListener('click', function () {
      var target = document.getElementById(btn.getAttribute('data-scroll-to'));
      if (target) target.scrollIntoView({ behavior: 'smooth', block: 'start' });
      closeNav();
    });
  });

  /* ==================== Auth tabs (Registrieren / Anmelden) ==================== */
  var tabs = Array.prototype.slice.call(document.querySelectorAll('[data-auth-tab]'));
  var panels = {
    register: document.getElementById('hosted-register-form'),
    login: document.getElementById('hosted-login-form')
  };
  var statusBox = document.getElementById('auth-status');

  function activateTab(name) {
    tabs.forEach(function (tab) {
      var active = tab.getAttribute('data-auth-tab') === name;
      tab.classList.toggle('active', active);
      tab.setAttribute('aria-selected', String(active));
      tab.tabIndex = active ? 0 : -1;
    });
    Object.keys(panels).forEach(function (key) {
      if (panels[key]) panels[key].hidden = key !== name;
    });
    if (statusBox) {
      statusBox.hidden = true;
      statusBox.textContent = '';
      statusBox.className = 'auth-status';
    }
  }

  tabs.forEach(function (tab, index) {
    tab.addEventListener('click', function () {
      activateTab(tab.getAttribute('data-auth-tab'));
    });
    tab.addEventListener('keydown', function (event) {
      if (event.key !== 'ArrowRight' && event.key !== 'ArrowLeft') return;
      event.preventDefault();
      var next = (index + (event.key === 'ArrowRight' ? 1 : -1) + tabs.length) % tabs.length;
      activateTab(tabs[next].getAttribute('data-auth-tab'));
      tabs[next].focus();
    });
  });

  /* ==================== Hosted-tier form submission ==================== */
  async function submitHostedAuth(form, mode) {
    var usernameInput = form.querySelector('input[name="username"]');
    var email = form.querySelector('input[name="email"]');
    var password = form.querySelector('input[name="password"]');
    var submitBtn = form.querySelector('button[type="submit"]');
    var usernameValue = usernameInput ? usernameInput.value.trim() : (email ? email.value.trim() : '');
    var passwordValue = password ? password.value : '';

    if (
      !usernameValue ||
      !passwordValue ||
      (mode === 'register' && (passwordValue.length < 10 ||
        !/[A-Za-z]/.test(passwordValue) || !/[0-9]/.test(passwordValue)))
    ) {
      showStatus(
        'Bitte gültigen Benutzernamen und Passwort eingeben' +
          (mode === 'register' ? ' (mind. 10 Zeichen, Buchstaben und Ziffern)' : '') + '.',
        'warn'
      );
      return;
    }

    var base = getApiBase(form);
    var endpoint = base + (mode === 'register' ? '/register' : '/login');
    var originalLabel = submitBtn ? submitBtn.textContent : '';
    if (submitBtn) {
      submitBtn.disabled = true;
      submitBtn.textContent = 'Verbinde mit gehostetem Dienst …';
    }

    try {
      var controller = new AbortController();
      var timer = setTimeout(function () { controller.abort(); }, 6000);
      var response;
      try {
        response = await fetch(endpoint, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
          body: JSON.stringify({ username: usernameValue, password: passwordValue }),
          signal: controller.signal
        });
      } finally {
        clearTimeout(timer);
      }

      if (!response.ok) {
        var detail = '';
        try {
          var errBody = await response.json();
          detail = errBody.detail || errBody.message || '';
        } catch (_) { /* non-JSON error body */ }
        showStatus(
          'Gehosteter Dienst antwortete mit HTTP ' + response.status + (detail ? ': ' + detail : '') + '.',
          'error'
        );
        return;
      }

      showStatus(
        mode === 'register'
          ? 'Gehostetes Konto angelegt. Die Anmeldung wird vom gehosteten Backend freigeschaltet.'
          : 'Anmeldung beim gehosteten Dienst erfolgreich.',
        'success'
      );
      if (password) password.value = '';
    } catch (error) {
      showStatus('Gehostetes Backend nicht konfiguriert oder nicht erreichbar (' + base + ').', 'error');
    } finally {
      if (submitBtn) {
        submitBtn.disabled = false;
        submitBtn.textContent = originalLabel;
      }
    }
  }

  if (panels.register) {
    panels.register.addEventListener('submit', function (event) {
      event.preventDefault();
      submitHostedAuth(panels.register, 'register');
    });
  }
  if (panels.login) {
    panels.login.addEventListener('submit', function (event) {
      event.preventDefault();
      submitHostedAuth(panels.login, 'login');
    });
  }

  /* Expose configured API base for display */
  var apiBaseCode = document.querySelector('code[data-hosted-api-base]');
  if (apiBaseCode) {
    apiBaseCode.textContent = getApiBase(panels.register || panels.login);
  }

  /* ==================== Copy-to-clipboard for quickstart commands ==================== */
  document.querySelectorAll('[data-copy]').forEach(function (button) {
    button.addEventListener('click', async function () {
      var block = button.closest('.code-block');
      var code = block && block.querySelector('[data-copy-target]');
      if (!code) return;
      var text = code.textContent;
      var original = button.textContent;
      try {
        if (navigator.clipboard && navigator.clipboard.writeText) {
          await navigator.clipboard.writeText(text);
        } else {
          var area = document.createElement('textarea');
          area.value = text;
          area.setAttribute('readonly', '');
          area.style.position = 'fixed';
          area.style.opacity = '0';
          document.body.appendChild(area);
          area.select();
          var ok = document.execCommand('copy');
          document.body.removeChild(area);
          if (!ok) throw new Error('copy failed');
        }
        button.textContent = 'Kopiert ✓';
      } catch (_) {
        button.textContent = 'Kopieren fehlgeschlagen';
      }
      setTimeout(function () { button.textContent = original; }, 2000);
    });
  });
})();
