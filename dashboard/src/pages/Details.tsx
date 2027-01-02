import { useState } from "react";
import { useNavigate } from "react-router";
import { mutate } from "swr";

import { type Server, send } from "../api";
import { Field, Problem, useAction, When } from "../parts";

export function Details({ server }: { server: Server }) {
  const rename = useAction();
  const [saved, setSaved] = useState(false);
  return (
    <>
      <title>{`Details of ${server.name}`}</title>
      <h2>Address</h2>
      <p>
        We send the tests to <code>{server.targetUrl}</code>. To use a different address, add a new server.
      </p>
      <p>
        Added <When at={server.createdAt} />.
      </p>

      <h2>Name</h2>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          const name = new FormData(event.currentTarget).get("name");
          setSaved(false);
          void rename.run(async () => {
            await send("PATCH", `/api/endpoints/${server.id}`, { name });
            await mutate("/api/endpoints");
            setSaved(true);
          });
        }}
      >
        <Field label="Name of this server">
          {(ids) => <input {...ids} name="name" required maxLength={100} defaultValue={server.name} autoComplete="off" />}
        </Field>
        <Problem error={rename.error} />
        <button disabled={rename.busy}>Save name</button>
        {saved ? (
          <span role="status" className="saved">
            Saved
          </span>
        ) : null}
      </form>

      <h2>Delete this server</h2>
      <p>This also deletes its webhooks, test secret and reports. You cannot get them back.</p>
      <DeleteServer server={server} />
    </>
  );
}

export function DeleteServer({ server }: { server: Server }) {
  const navigate = useNavigate();
  const remove = useAction();
  const [asking, setAsking] = useState(false);
  return (
    <>
      <Problem error={remove.error} />
      {asking ? (
        <div className="buttons">
          <button
            type="button"
            autoFocus
            disabled={remove.busy}
            onClick={() =>
              remove.run(async () => {
                await send("DELETE", `/api/endpoints/${server.id}`);
                await navigate("/");
                await mutate("/api/endpoints");
              })
            }
          >
            Delete {server.name} for good
          </button>
          <button type="button" className="quiet" onClick={() => setAsking(false)}>
            Keep it
          </button>
        </div>
      ) : (
        <button type="button" className="quiet" onClick={() => setAsking(true)}>
          Delete this server
        </button>
      )}
    </>
  );
}
