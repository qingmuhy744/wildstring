package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime/multipart"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

const wsHelp = `ws [--server URL] [--token TOKEN] [--allow-http] [--json] COMMAND
  auth status
  search QUERY [--kinds podcast,ebook,audiobook,note,lyrics] [--limit N]
  notify test [--target ID]
  upload cover FILE
  cover set (--album ID|--track ID|--book ID|--podcast ID) --file FILE [--title TITLE] [--library ID]
  cover preview (--track ID|--book ID) --out FILE
  upload music FILE_OR_DIR --library ID [--artist ARTIST] [--album ALBUM] [--auto-scan]
  upload book FILE --library ID [--book ID]

Use WILDSTRING_URL and WILDSTRING_TOKEN (or WILDSTRING_MCP_URL and WILDSTRING_MCP_TOKEN).
Search needs library:read, plus books:text for book text and notes:read for notes.
Notify test needs personal:write. Omit --target to test all enabled targets (also needs notifications:read).
Uploads and previews need media:upload. Cover drafts also need drafts:write.
--auto-scan submits one library task (library:manage, manager only).`

type wsClient struct {
	base, token string
	http        *http.Client
	progress    io.Writer
}

func wsURL(raw string, allowHTTP bool) (string, error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u.Hostname() == "" || u.User != nil || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" {
		return "", errors.New("configure --server or WILDSTRING_URL with a server URL without credentials, query or fragment")
	}
	host := u.Hostname()
	if u.Scheme != "https" && !(u.Scheme == "http" && (allowHTTP || strings.EqualFold(host, "localhost") || net.ParseIP(host).IsLoopback())) {
		return "", errors.New("use HTTPS or explicitly allow HTTP outside loopback")
	}
	return strings.TrimSuffix(strings.TrimRight(u.String(), "/"), "/mcp") + "/api/v1", nil
}

func wsOption(flag, env, fallback string) string {
	if flag != "" {
		return flag
	}
	return environment(env, os.Getenv(fallback))
}

func runWS(args []string, out, progress io.Writer) error {
	// Accept options on either side of the command and its file argument.
	options := map[string]string{}
	var parts []string
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if arg == "--" {
			parts = append(parts, args[i+1:]...)
			break
		}
		key, value, set := strings.Cut(arg, "=")
		switch key {
		case "--help", "-h", "help":
			fmt.Fprintln(out, wsHelp)
			return nil
		case "--allow-http", "--json", "--auto-scan":
			if set {
				return errors.New("boolean flag does not take a value")
			}
			value = "true"
		case "--server", "--token", "--library", "--artist", "--album", "--track", "--book", "--podcast", "--file", "--out", "--title", "--kinds", "--limit", "--target":
			if !set {
				i++
				if i == len(args) || strings.HasPrefix(args[i], "--") {
					return fmt.Errorf("missing value for %s", key)
				}
				value = args[i]
			}
			if strings.TrimSpace(value) == "" {
				return fmt.Errorf("missing value for %s", key)
			}
		default:
			if strings.HasPrefix(arg, "-") {
				return errors.New("unknown option (see ws --help)")
			}
			parts = append(parts, arg)
			continue
		}
		if _, exists := options[key]; exists {
			return fmt.Errorf("repeated option %s", key)
		}
		options[key] = value
	}
	if len(parts) < 2 {
		return errors.New(wsHelp)
	}
	action, operands := parts[0]+" "+parts[1], parts[2:]
	if parts[0] == "search" {
		action, operands = parts[0], parts[1:]
	}
	flags := map[string]string{
		"search": "--kinds --limit", "notify test": "--target",
		"auth status": "", "upload cover": "",
		"upload music":  "--library --artist --album --auto-scan",
		"upload book":   "--library --book",
		"cover set":     "--album --track --book --podcast --library --file --title",
		"cover preview": "--track --book --out",
	}
	allowed, exists := flags[action]
	want := 2
	if parts[0] == "upload" {
		want++
	}
	if !exists || len(parts) != want {
		return errors.New(wsHelp)
	}
	for flag := range options {
		if !strings.Contains(" --server --token --json --allow-http "+allowed+" ", " "+flag+" ") {
			return fmt.Errorf("unexpected %s for %s", flag, action)
		}
	}
	server := wsOption(options["--server"], "WILDSTRING_URL", "WILDSTRING_MCP_URL")
	base, err := wsURL(server, options["--allow-http"] != "" || os.Getenv("WILDSTRING_ALLOW_HTTP") == "true")
	if err != nil {
		return err
	}
	token := strings.TrimSpace(wsOption(options["--token"], "WILDSTRING_TOKEN", "WILDSTRING_MCP_TOKEN"))
	if !strings.HasPrefix(token, "ws_") || strings.ContainsAny(token, " \r\n\t") {
		return errors.New("configure WILDSTRING_TOKEN with a ws_ credential")
	}
	if options["--json"] != "" {
		progress = io.Discard
	}
	client := wsClient{base, token, &http.Client{Timeout: 30 * time.Minute, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}, progress}
	result, err := client.execute(action, operands, options)
	if err != nil && options["--json"] != "" {
		if result == nil {
			result = object{}
		}
		result["error"] = err.Error()
	}
	if result != nil {
		var data []byte
		if options["--json"] != "" {
			data, _ = json.Marshal(result)
		} else {
			data, _ = json.MarshalIndent(result, "", "  ")
		}
		if _, writeErr := fmt.Fprintln(out, strings.ReplaceAll(string(data), token, "[redacted]")); writeErr != nil {
			return writeErr
		}
	}
	if err != nil {
		return errors.New(strings.ReplaceAll(err.Error(), token, "[redacted]"))
	}
	return nil
}

func (c wsClient) execute(action string, operands []string, opts map[string]string) (object, error) {
	lib := opts["--library"]
	if (action == "upload music" || action == "upload book") && lib == "" {
		return nil, errors.New("--library is required")
	}
	switch action {
	case "search":
		args := object{"q": operands[0]}
		if kinds := opts["--kinds"]; kinds != "" {
			list := strings.Split(kinds, ",")
			for i, kind := range list {
				list[i] = strings.TrimSpace(kind)
			}
			args["kinds"] = list
		}
		if raw := opts["--limit"]; raw != "" {
			limit, err := strconv.Atoi(raw)
			if err != nil || limit < 1 || limit > 30 {
				return nil, errors.New("--limit must be an integer from 1 to 30")
			}
			args["limit"] = limit
		}
		return c.tool("search_archive", args)
	case "notify test":
		return c.notifyTest(opts["--target"])
	case "auth status":
		doc, err := c.request("/agent/capabilities", "", nil, "")
		if err != nil {
			return nil, err
		}
		return object{"user": doc["user"], "profile": doc["profile"], "scopes": doc["scopes"]}, nil
	case "upload cover":
		return c.upload("/agent/uploads/cover", operands[0], "", nil)
	case "upload music":
		return c.music(operands[0], lib, opts)
	case "upload book":
		path := "/books"
		if id := opts["--book"]; id != "" {
			path += "/" + url.PathEscape(id) + "/ebook"
		}
		return c.upload(path, operands[0], "", map[string]string{"library_id": lib})
	}
	var kind, id string
	for _, k := range []string{"track", "book", "album", "podcast"} {
		if v := opts["--"+k]; v != "" {
			if kind != "" {
				return nil, errors.New("choose exactly one cover target")
			}
			kind, id = k, v
		}
	}
	if kind == "" {
		return nil, errors.New("missing cover target")
	}
	if action == "cover preview" {
		if opts["--out"] == "" {
			return nil, errors.New("--out is required")
		}
		return c.request("/"+kind+"s/"+url.PathEscape(id)+"/cover?size=320", "", nil, opts["--out"])
	}
	if opts["--file"] == "" {
		return nil, errors.New("--file is required")
	}
	asset, err := c.upload("/agent/uploads/cover", opts["--file"], "", nil)
	if err != nil {
		return nil, err
	}
	ref, _ := asset["asset_id"].(string)
	if ref == "" {
		return nil, errors.New("missing uploaded asset reference")
	}
	title := opts["--title"]
	if title == "" {
		title = "更新封面"
	}
	payload := object{"upload_asset_id": ref, kind + "_id": id}
	if lib != "" {
		payload["library_id"] = lib
	}
	result, err := c.tool("create_draft", object{"kind": "cover", "title": title, "payload": payload})
	if err != nil {
		return asset, err
	}
	return result, nil
}

func (c wsClient) notifyTest(target string) (object, error) {
	const path = "/agent/notification-targets"
	test := func(id string) (object, error) {
		return c.request(path+"/"+url.PathEscape(id)+"/test", "application/json", strings.NewReader("{}"), "")
	}
	if target != "" {
		return test(target)
	}
	results := []object{}
	failed := 0
	for offset := 0; ; {
		page, err := c.request(path+"?limit=100&offset="+strconv.Itoa(offset), "", nil, "")
		if err != nil {
			return nil, err
		}
		items, ok := page["items"].([]any)
		if !ok {
			return nil, errors.New("invalid notification targets")
		}
		for _, item := range items {
			t := remoteObject(item)
			if t["enabled"] != true {
				continue
			}
			id := remoteText(t["id"])
			result, err := test(id)
			if err != nil {
				failed++
				result = object{"ok": false, "error": err.Error()}
			}
			result["id"], result["name"], result["kind"] = id, t["name"], t["kind"]
			results = append(results, result)
		}
		offset += len(items)
		total, _ := page["total"].(float64)
		if len(items) == 0 || float64(offset) >= total {
			break
		}
	}
	summary := object{"items": results, "total": len(results), "failed": failed}
	if failed > 0 {
		return summary, fmt.Errorf("%d notification test(s) failed", failed)
	}
	return summary, nil
}

func (c wsClient) tool(name string, args object) (object, error) {
	data, err := json.Marshal(args)
	if err != nil {
		return nil, err
	}
	resp, err := c.request("/agent/tools/"+name, "application/json", bytes.NewReader(data), "")
	if err != nil {
		return nil, err
	}
	result, ok := resp["result"].(map[string]any)
	if !ok {
		return nil, errors.New("invalid tool response")
	}
	return result, nil
}

func (c wsClient) request(path, contentType string, body io.Reader, preview string) (object, error) {
	method := "GET"
	if body != nil {
		method = "POST"
	}
	req, err := http.NewRequest(method, c.base+path, body)
	if err != nil {
		return nil, errors.New("invalid request URL")
	}
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	req.Header.Set("Authorization", "Bearer "+c.token)
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, errors.New("request failed; check server address and connectivity")
	}
	defer resp.Body.Close()
	const limit = 1 << 20
	data, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil || len(data) > limit {
		return nil, errors.New("invalid or oversized response")
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		var e struct {
			Detail string `json:"detail"`
		}
		_ = json.Unmarshal(data, &e)
		if len(e.Detail) > 120 || strings.ContainsAny(e.Detail, "\n\r/\\") {
			e.Detail = ""
		}
		return nil, fmt.Errorf("HTTP %d %s", resp.StatusCode, e.Detail)
	}
	if preview != "" {
		if !validCachedThumbnail(data, 320) {
			return nil, errors.New("invalid JPEG thumbnail")
		}
		f, err := os.CreateTemp(filepath.Dir(preview), ".ws-preview-*")
		if err != nil {
			return nil, err
		}
		defer os.Remove(f.Name())
		_, err = f.Write(data)
		if err = errors.Join(err, f.Close()); err != nil {
			return nil, err
		}
		if err = os.Rename(f.Name(), preview); err != nil {
			return nil, err
		}
		return object{"size_bytes": len(data), "mime_type": "image/jpeg"}, nil
	}
	var doc object
	if err = json.Unmarshal(data, &doc); err != nil || doc == nil {
		return nil, errors.New("invalid server response")
	}
	return doc, nil
}

// Build just the MIME headers in memory. Stream each file directly from disk,
// including a matching sidecar in the same submission as its audio.
func (c wsClient) upload(path, file, sidecar string, fields map[string]string) (object, error) {
	var headers bytes.Buffer
	mp := multipart.NewWriter(&headers)
	for k, v := range fields {
		if v != "" {
			if err := mp.WriteField(k, v); err != nil {
				return nil, err
			}
		}
	}
	var parts []io.Reader
	for _, p := range []struct{ key, name string }{{"file", file}, {"lyrics", sidecar}} {
		if p.name == "" {
			continue
		}
		f, err := os.Open(p.name)
		if err != nil {
			return nil, err
		}
		defer f.Close()
		stat, err := f.Stat()
		if err != nil || !stat.Mode().IsRegular() || strings.ContainsAny(stat.Name(), "\r\n") {
			return nil, errors.New("invalid input file")
		}
		if _, err = mp.CreateFormFile(p.key, stat.Name()); err != nil {
			return nil, err
		}
		parts = append(parts, strings.NewReader(headers.String()), f)
		headers.Reset()
	}
	if err := mp.Close(); err != nil {
		return nil, err
	}
	return c.request(path, mp.FormDataContentType(), io.MultiReader(append(parts, &headers)...), "")
}
