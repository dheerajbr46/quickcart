#!/usr/bin/env python3
"""Generates quickcart-realm.json (run: python3 infra/keycloak/gen-realm.py).

Secrets are NOT in the file: Keycloak resolves ${SEED_USER_PASSWORD} and ${LOADTEST_CLIENT_SECRET} from the
container's environment when it imports the realm (values come from .env, see .env.example).

User ids are fixed and equal to the domain ids, so the token's `sub` is the customerId / riderId the services
store (ADR-0012):
  riderN    01954a5e-1000-7000-8000-%012d   (same ids as the dispatch seed and the rider-simulator)
  customerN 01954a5e-2000-7000-8000-%012d
  ops1 / admin1  01954a5e-3000-7000-8000-000000000001 / ...002
  shopperN  01954a5e-4000-7000-8000-%012d   (N = 1..1000, customers for the k6 load tests)
"""
import json
import pathlib

AUDIENCE = "quickcart-api"


def user(username, uid, roles):
    return {
        "id": uid,
        "username": username,
        "enabled": True,
        # Keycloak 24+ asks users without these to "verify profile", and a direct grant then fails with
        # "Account is not fully set up".
        "email": f"{username}@quickcart.local",
        "emailVerified": True,
        "firstName": username.rstrip("0123456789").capitalize(),
        "lastName": username[len(username.rstrip("0123456789")):] or "User",
        "credentials": [{"type": "password", "value": "${SEED_USER_PASSWORD}", "temporary": False}],
        "realmRoles": roles,
    }


def audience_mapper():
    return {
        "name": "quickcart-api-audience",
        "protocol": "openid-connect",
        "protocolMapper": "oidc-audience-mapper",
        "config": {"included.custom.audience": AUDIENCE, "access.token.claim": "true", "id.token.claim": "false"},
    }


users = [user(f"customer{n}", f"01954a5e-2000-7000-8000-{n:012d}", ["customer"]) for n in range(1, 6)]
users += [user(f"rider{n}", f"01954a5e-1000-7000-8000-{n:012d}", ["rider"]) for n in range(1, 31)]   # dispatch seeds 30
# Load-test customers: the gateway limits orders per user (5/s, burst 10), so a flash sale needs many distinct
# buyers rather than one user hammering the API (load-tests/flash-sale.js).
SHOPPERS = 1000
users += [user(f"shopper{n}", f"01954a5e-4000-7000-8000-{n:012d}", ["customer"]) for n in range(1, SHOPPERS + 1)]
users += [user("ops1", "01954a5e-3000-7000-8000-000000000001", ["ops"]),
          user("admin1", "01954a5e-3000-7000-8000-000000000002", ["admin", "ops"])]

realm = {
    "realm": "quickcart",
    "enabled": True,
    "sslRequired": "none",                 # local only: host requests reach Keycloak through Docker's NAT, not as localhost
    "accessTokenLifespan": 900,            # 15 min: long enough for a load test, short enough to matter
    # Refresh tokens rotate: each one works once, the response carries the next. A stolen one that is used after
    # the client used it (or vice versa) is refused. The tracking page refreshes one call at a time for this.
    "revokeRefreshToken": True,
    "refreshTokenMaxReuse": 0,
    "registrationAllowed": False,
    "roles": {"realm": [{"name": r, "description": d} for r, d in [
        ("customer", "Places and tracks own orders"),
        ("rider", "Accepts offers and delivers"),
        ("ops", "Reads any order/payment, operates admin endpoints"),
        ("admin", "Catalog and stock writes"),
    ]]},
    "clients": [
        {
            "clientId": "quickcart-web",
            "name": "QuickCart tracking page",
            "enabled": True,
            "publicClient": True,
            "standardFlowEnabled": True,
            "directAccessGrantsEnabled": False,
            "implicitFlowEnabled": False,
            "redirectUris": ["http://localhost:8085/*", "http://localhost:8080/*"],
            "webOrigins": ["http://localhost:8085", "http://localhost:8080"],
            "attributes": {"pkce.code.challenge.method": "S256", "post.logout.redirect.uris": "+"},
            "protocolMappers": [audience_mapper()],
        },
        {
            "clientId": "quickcart-loadtest",
            "name": "k6, smoke test and rider-simulator (password grant, local only)",
            "enabled": True,
            "publicClient": False,
            "clientAuthenticatorType": "client-secret",
            "secret": "${LOADTEST_CLIENT_SECRET}",
            "standardFlowEnabled": False,
            "directAccessGrantsEnabled": True,
            "serviceAccountsEnabled": False,
            "protocolMappers": [audience_mapper()],
        },
    ],
    "users": users,
}

out = pathlib.Path(__file__).with_name("quickcart-realm.json")
out.write_text(json.dumps(realm, indent=2) + "\n")
print(f"wrote {out} ({len(users)} users)")
