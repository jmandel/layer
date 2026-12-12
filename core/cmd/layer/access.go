package main

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"personal-layer/core"
	"personal-layer/core/access"
)

// Owner is the admin principal on the desktop: whoever runs `layer` without
// $LAYER_PRINCIPAL. Helpers run with LAYER_PRINCIPAL=helper:<name> (set by
// `layer helpers`, which also passes it to the unlock agent) and get only
// their namespaces and grants from $LAYER_HOME/access.json
// (core/access.Default when absent).
//
// On woodear this is enforcement against mistakes, not against a hostile
// helper: helpers run as the same user, and a helper could leave
// LAYER_PRINCIPAL unset while an unlock agent is running (the device key
// itself stays in device.keyguard; docs/key-protection.md).
const owner = "owner"

func principal() string {
	if p := os.Getenv("LAYER_PRINCIPAL"); p != "" {
		return p
	}
	return owner
}

func accessPath() string { return filepath.Join(home(), "access.json") }

func loadPolicy() (*access.Policy, error) { return access.Load(accessPath(), owner) }

// guardedLayer applies the policy to the CLI's data commands.
type guardedLayer struct {
	l   *core.Layer
	p   *access.Policy
	who string
}

func (g guardedLayer) get(coll, id string) (map[string]json.RawMessage, error) {
	if err := g.p.CheckRead(g.who, coll, id); err != nil {
		return nil, err
	}
	return g.p.FilterRecord(g.who, coll, id, g.l.State().Get(coll, id)), nil
}

func (g guardedLayer) ids(coll string) []string {
	return g.p.FilterIDs(g.who, coll, g.l.State().IDs(coll))
}

func (g guardedLayer) set(coll, id string, fields map[string]json.RawMessage) error {
	names := make([]string, 0, len(fields))
	for f := range fields {
		names = append(names, f)
	}
	if err := g.p.CheckWrite(g.who, coll, id, names); err != nil {
		return err
	}
	g.l.Set(coll, id, fields)
	return nil
}

func (g guardedLayer) del(coll, id string) error {
	if err := g.p.CheckWrite(g.who, coll, id, nil); err != nil {
		return err
	}
	g.l.Delete(coll, id)
	return nil
}

// cmdAccess: `layer access` shows the policy; allow/deny/revoke/forget edit it.
func cmdAccess(args []string) error {
	if principal() != owner {
		return fmt.Errorf("%w: only the owner manages access", access.ErrDenied)
	}
	p, err := loadPolicy()
	if err != nil {
		return err
	}
	if len(args) == 0 {
		fmt.Println("namespaces:")
		for who, ns := range p.Namespaces {
			fmt.Printf("  %s  %s\n", who, strings.Join(ns, " "))
		}
		fmt.Println("shared:", strings.Join(p.Shared, " "))
		fmt.Println("grants:")
		for _, g := range p.Grants {
			fmt.Printf("  %s  %s%s%s\n", g.Principal, g.Prefix, rw(g.Write), fieldList(g.Fields))
		}
		if len(p.Requests) > 0 {
			fmt.Println("requests:")
			for _, r := range p.Requests {
				fmt.Printf("  %s  %s%s%s  %s\n", r.Principal, r.Prefix, rw(r.Write), fieldList(r.Fields), r.Reason)
			}
		}
		return nil
	}
	need := func(n int) error {
		if len(args) != n {
			return fmt.Errorf("usage: layer access allow|deny|revoke PRINCIPAL PREFIX | forget PRINCIPAL | declare PRINCIPAL PREFIX...")
		}
		return nil
	}
	switch args[0] {
	case "allow":
		if err := need(3); err != nil {
			return err
		}
		err = p.Allow(args[1], args[2])
	case "deny":
		if err := need(3); err != nil {
			return err
		}
		p.Deny(args[1], args[2])
	case "revoke":
		if err := need(3); err != nil {
			return err
		}
		p.Revoke(args[1], args[2])
	case "forget":
		if err := need(2); err != nil {
			return err
		}
		p.Forget(args[1])
	case "declare":
		if len(args) < 3 {
			return need(-1)
		}
		_, refused := p.Declare(args[1], args[2:])
		if len(refused) > 0 {
			fmt.Fprintln(os.Stderr, "refused (overlaps another owner, reserved, or invalid):", strings.Join(refused, " "))
		}
	default:
		return need(-1)
	}
	if err != nil {
		return err
	}
	return p.Save(accessPath())
}

func rw(write bool) string {
	if write {
		return " read+write"
	}
	return " read"
}

func fieldList(f []string) string {
	if len(f) == 0 {
		return ""
	}
	return " (" + strings.Join(f, ", ") + ")"
}
