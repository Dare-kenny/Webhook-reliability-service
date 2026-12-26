const $ = (id) => document.getElementById(id);

async function api(method, path, body) {
  const csrf = document.cookie.match(/(?:^|; )XSRF-TOKEN=([^;]+)/)?.[1] ?? "";
  const response = await fetch(path, {
    method,
    headers: { "Content-Type": "application/json", "X-XSRF-TOKEN": decodeURIComponent(csrf) },
    body: body && JSON.stringify(body),
  });
  if (!response.ok) {
    const problem = await response.json().catch(() => ({}));
    const error = new Error(problem.detail ?? `The service answered ${response.status}. Reload the page and try again.`);
    error.status = response.status;
    throw error;
  }
  return response;
}

function showKeys(keys) {
  // textContent, never innerHTML: names are typed by users.
  $("keys").replaceChildren(
    ...keys.map((key) => {
      const item = document.createElement("li");
      const name = document.createElement("span");
      const hint = document.createElement("code");
      const revoke = document.createElement("button");
      name.textContent = key.name;
      hint.textContent = `${key.hint}...`;
      revoke.textContent = "Revoke";
      revoke.className = "quiet revoke";
      revoke.setAttribute("aria-label", `Revoke ${key.name}`);
      revoke.addEventListener("click", () => run(async () => {
        await api("DELETE", `/api/keys/${key.id}`);
        await loadKeys();
      }));
      item.append(name, hint, revoke);
      return item;
    }),
  );
  $("no-keys").hidden = keys.length > 0;
}

async function loadKeys() {
  showKeys(await (await api("GET", "/api/keys")).json());
}

async function run(action) {
  $("message").textContent = "";
  try {
    await action();
  } catch (error) {
    $("message").textContent = error.message;
  }
}

$("create").addEventListener("submit", (event) => {
  event.preventDefault();
  run(async () => {
    const created = await (await api("POST", "/api/keys", { name: $("name").value })).json();
    $("new-key").textContent = created.key;
    $("created").hidden = false;
    $("create").reset();
    await loadKeys();
  });
});

$("sign-out").addEventListener("click", () => run(async () => {
  await api("POST", "/logout");
  location.assign("/");
}));

run(async () => {
  if (new URLSearchParams(location.search).has("error")) {
    $("message").textContent = "GitHub sign-in did not finish. Try again.";
  }
  try {
    const me = await (await api("GET", "/api/me")).json();
    $("login").textContent = me.login;
    $("path").textContent = me.verificationPath;
    $("code").textContent = me.verificationCode;
    await loadKeys();
    $("signed-in").hidden = false;
  } catch (error) {
    if (error.status !== 401) throw error;
    $("signed-out").hidden = false;
  }
});
