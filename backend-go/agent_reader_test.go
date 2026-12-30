package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"unicode/utf16"
)

func readerTestServer(t *testing.T) (*server, *http.ServeMux) {
	t.Helper()
	ctx, s := isolatedContractServer(t)

	for _, role := range []string{"owner", "listener"} {
		if _, err := s.db.Exec(ctx, `INSERT INTO users(id,username,profile,password_hash) VALUES($1,$1,CASE WHEN $1='owner' THEN 'owner' ELSE 'user' END,'x')`, role); err != nil {
			t.Fatal(err)
		}
		if _, err := s.db.Exec(ctx, `INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,$2,now()+interval '1 hour')`, tokenHash(role), role); err != nil {
			t.Fatal(err)
		}
	}
	mux := http.NewServeMux()
	s.registerAgent(mux)
	s.registerAgentModels(mux)
	s.registerAgentMemory(mux)
	s.registerBooks(mux)
	return s, mux
}

func TestReaderScopedConversationsAndAsk(t *testing.T) {
	s, mux := readerTestServer(t)
	ctx := t.Context()
	exec := func(sql string) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO book_libraries(id,name) VALUES('lib','Restricted'); INSERT INTO book_library_grants(library_id,user_id,role) VALUES('lib','owner','manager');
 INSERT INTO books(id,library_id,title,path,authors,sha256,reader_revision,chapters,total_chars)
 VALUES('book','lib','书名剧透','example.txt','[]','abc','rev1',
 '[{"blocks":[{"text":"海宁第一次到车站。"},{"text":"海宁写信。"},{"text":"海宁寄信。"},{"text":"海宁买票。"}]},
 {"blocks":[{"text":"前文😀海宁未来剧透。"}]}]',32)`)
	user := "owner"
	call := func(method, path string, body any, status int) object {
		t.Helper()
		data, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		r := httptest.NewRequest(method, "/api/v1"+path, bytes.NewReader(data))
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: user})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s %s got %d wanted %d, %s", method, path, w.Code, status, w.Body)
		}
		var result object
		if err = json.Unmarshal(w.Body.Bytes(), &result); err != nil {
			t.Fatal(err)
		}
		return result
	}
	prompts := make(chan string, 10)
	takePrompt := func() string {
		t.Helper()
		select {
		case text := <-prompts:
			return text
		default:
			t.Fatal("reader did not send a model request")
			return ""
		}
	}
	responses := make(chan string, 10)
	model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		prompts <- string(data)
		var reply string
		select {
		case reply = <-responses:
		default:
			t.Error("unexpected reader model request")
		}
		if reply == "" {
			w.WriteHeader(502)
			return
		}
		writeJSON(w, 200, object{"choices": []object{{"message": object{"role": "assistant", "content": reply}}}})
	}))
	defer model.Close()
	connection := call("POST", "/agent/connections", object{"name": "synthetic", "base_url": model.URL, "model": "reader"}, 200)["id"]
	const base = "/agent/conversations"
	const byBook = base + "?scope=book&book_id=book"
	scoped := object{"scope": "book", "book_id": "book"}
	call("GET", base+"?scope=book", nil, 422)
	call("POST", base, object{"scope": "assistant", "book_id": "book"}, 422)
	call("POST", base, object{"scope": "book"}, 422)
	user = "listener"
	call("POST", base, scoped, 404)
	exec("INSERT INTO book_library_grants VALUES('lib','listener')")
	listenerPath := base + "/" + call("POST", base, scoped, 200)["id"].(string)
	exec("DELETE FROM book_library_grants WHERE user_id='listener'")
	call("GET", listenerPath, nil, 404)
	call("PATCH", listenerPath, object{"title": "forbidden"}, 404)
	call("DELETE", listenerPath+"/summary", nil, 404)
	call("DELETE", byBook, nil, 404)
	user = "owner"
	call("GET", listenerPath, nil, 404)
	member := call("POST", base, scoped, 200)
	if member["book_id"] != "book" || member["scope"] != "book" {
		t.Fatal(member)
	}
	path := base + "/" + member["id"].(string)
	global := base + "/" + call("POST", base, object{}, 200)["id"].(string)
	manifest := call("GET", "/books/book/ebook/manifest", nil, 200)
	if manifest["content_revision"] != "rev1" {
		t.Fatal(manifest)
	}
	end := readerPosition{1, 0, 5}
	later := readerPosition{1, 0, 10}
	scope := object{"book_id": "book", "mode": "safe", "sha256": "abc", "revision": "rev1", "subject": "海宁", "start": readerPosition{1, 0, 3}, "end": end}
	body := object{"reader": scope, "content": "海宁是谁", "connection_id": connection}
	call("POST", global+"/messages", body, 409)
	call("POST", path+"/messages", object{"content": "missing"}, 409)
	scope["revision"] = "old"
	call("POST", path+"/messages", body, 409)
	scope["revision"] = "rev1"
	scope["end"] = readerPosition{1, 0, 99}
	call("POST", path+"/messages", body, 422)
	scope["end"] = end
	responses <- ""
	failed := call("POST", path+"/messages", body, 200)
	run := failed["runs"].([]any)[0].(map[string]any)
	if run["status"] != "failed" {
		t.Fatal(run)
	}
	first := takePrompt()
	if strings.Contains(first, "剧透") || !strings.Contains(first, "第一次") || !strings.Contains(first, "买票") || strings.Contains(first, `"tools"`) {
		t.Fatalf("unsafe reading prompt: %s", first)
	}
	scope["end"] = later
	responses <- "回答 [1]"
	retry := call("POST", path+"/runs/"+run["id"].(string)+"/retry", object{"reader": scope}, 200)
	if prompt := takePrompt(); prompt != first {
		t.Fatalf("retry advanced the reading boundary: %s", prompt)
	}
	messages := retry["messages"].([]any)
	if len(messages) != 2 || messages[0].(map[string]any)["reader"] == nil || messages[1].(map[string]any)["passages"] == nil {
		t.Fatal(messages)
	}
	scope["mode"] = "full"
	call("POST", path+"/messages", body, 409)
	scope["mode"] = "safe"
	scope["start"] = nil
	scope["subject"] = ""
	body["content"] = "追问"
	responses <- "新回答"
	call("POST", path+"/messages", body, 200)
	if prompt := takePrompt(); strings.Contains(prompt, "剧透") || !strings.Contains(prompt, "海宁是谁") {
		t.Fatal(prompt)
	}
	scope["end"] = readerPosition{1, 0, 2}
	responses <- "回翻"
	call("POST", path+"/messages", body, 200)
	if prompt := takePrompt(); strings.Contains(prompt, "海宁是谁") {
		t.Fatal(prompt)
	}
	call("DELETE", base, nil, 200)
	if call("GET", byBook, nil, 200)["total"] != float64(1) || call("GET", base, nil, 200)["total"] != float64(0) {
		t.Fatal("history scopes mixed")
	}
	scope["end"] = end
	scope["subject"] = "海宁"
	scope["card"] = true
	body["history"] = []object{{"role": "user", "content": "过去的问题", "end": end}, {"role": "assistant", "content": "剧透", "end": later}, {"role": "assistant", "content": "无位置剧透"}}
	responses <- `{"identity":[{"text":"旅人","source":1}],"events":[{"text":"伪造","source":999}]}`
	result := call("POST", "/agent/reader/ask", body, 200)
	if result["content"] != "旅人 [1]" || result["card"] == nil || len(result["passages"].([]any)) == 0 {
		t.Fatal(result)
	}
	if prompt := takePrompt(); !strings.Contains(prompt, "过去的问题") || strings.Contains(prompt, "剧透") {
		t.Fatal(prompt)
	}
	scope["mode"] = "full"
	responses <- "invalid card"
	result = call("POST", "/agent/reader/ask", body, 200)
	if !strings.Contains(result["content"].(string), "第一次") || result["card"] != nil {
		t.Fatal(result)
	}
	if prompt := takePrompt(); !strings.Contains(prompt, "书名剧透") || !strings.Contains(prompt, "无位置剧透") {
		t.Fatal(prompt)
	}
	if call("GET", byBook, nil, 200)["total"] != float64(1) || len(call("GET", path, nil, 200)["messages"].([]any)) != 6 {
		t.Fatal("ephemeral question persisted")
	}
	call("DELETE", byBook, nil, 200)
	call("GET", path, nil, 404)
	if err := os.WriteFile(filepath.Join(s.media.Name(), "private.pdf"), makeMinimalPDF("Selected PDF text"), 0600); err != nil {
		t.Fatal(err)
	}
	exec("UPDATE books SET path='private.pdf',sha256='newpdf',reader_revision='r2' WHERE id='book'")
	area := object{"left": 0, "right": 1, "top": 0, "bottom": 0.2, "image": false}
	pdf := object{"book_id": "book", "mode": "safe", "sha256": "newpdf", "revision": "r2", "end": readerPosition{}, "pdf": area}
	vision := call("POST", "/agent/connections", object{"name": "pictures", "base_url": model.URL, "model": "vision"}, 200)["id"]
	call("PUT", "/agent/model-roles", object{"chat": connection, "vision": vision, "version": 1}, 200)
	ask := object{"reader": pdf, "content": "请赏析"}
	responses <- "已解读"
	if result := call("POST", "/agent/reader/ask", ask, 200); result["connection_id"] != connection {
		t.Fatal(result)
	}
	if p := takePrompt(); !strings.Contains(p, "Selected PDF text") || strings.Contains(p, "海宁") {
		t.Fatal("wrong PDF text selection", p)
	}
	user = "listener"
	call("POST", "/agent/reader/ask", object{"reader": pdf, "content": "请赏析", "connection_id": connection}, 404)
	user = "owner"
	if call("GET", byBook, nil, 200)["total"] != float64(0) {
		t.Fatal("temporary PDF question persisted")
	}
	area["image"] = true
	pdfPath := base + "/" + call("POST", base, scoped, 200)["id"].(string)
	responses <- "图片解读"
	if result := call("POST", pdfPath+"/messages", ask, 200); result["connection_id"] != vision {
		t.Fatal(result)
	}
	if p := takePrompt(); !strings.Contains(p, "data:image/jpeg;base64,") || strings.Contains(p, "Selected PDF text") {
		t.Fatal("wrong PDF image selection")
	}
	stored, _ := json.Marshal(call("GET", pdfPath, nil, 200))
	if bytes.Contains(stored, []byte("base64,")) || !bytes.Contains(stored, []byte(`"pdf"`)) {
		t.Fatal("expected coordinates without embedded image")
	}
	exec("UPDATE books SET reader_revision='r3' WHERE id='book'")
	call("POST", pdfPath+"/messages", ask, 409)

}

func TestReaderFontLifecycle(t *testing.T) {
	s, mux := readerTestServer(t)
	user := "owner"
	request := func(method, url string, data []byte, etag string, status int) *httptest.ResponseRecorder {
		t.Helper()
		var b bytes.Buffer
		r := httptest.NewRequest(method, "/api/v1/reader-fonts"+url, nil)
		if method == "POST" {
			form := multipart.NewWriter(&b)
			part, err := form.CreateFormFile("file", "sample.ttf")
			if err != nil {
				t.Fatal(err)
			}
			if _, err = part.Write(data); err != nil {
				t.Fatal(err)
			}
			if err = form.Close(); err != nil {
				t.Fatal(err)
			}
			r.Body = io.NopCloser(&b)
			r.Header.Set("Content-Type", form.FormDataContentType())
		}
		r.AddCookie(&http.Cookie{Name: cookieName, Value: user})
		r.Header.Set("X-Wildstring-Client", "web")
		r.Header.Set("If-None-Match", etag)
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s %s status %d, expected %d: %s", method, url, w.Code, status, w.Body)
		}
		return w
	}
	const family = "合成字体"
	chars := utf16.Encode([]rune(family))
	data := make([]byte, 62+2*len(chars))
	put := binary.BigEndian.PutUint16
	copy(data, "\x00\x01\x00\x00")
	put(data[4:], 2)
	copy(data[12:], "head")
	copy(data[28:], "name")
	binary.BigEndian.PutUint32(data[36:], 44)
	binary.BigEndian.PutUint32(data[40:], uint32(len(data)-44))
	for i, v := range []uint16{0, 1, 18, 3, 1, 0x804, 1, uint16(len(chars) * 2), 0} {
		put(data[44+2*i:], v)
	}
	for i, v := range chars {
		put(data[62+2*i:], v)
	}
	otf := bytes.Clone(data)
	copy(otf, "OTTO")
	if format, name, err := inspectReaderFont(otf); err != nil || format != "otf" || name != family {
		t.Fatalf("invalid OTF metadata %s %s %v", format, name, err)
	}
	request("POST", "", data[:len(data)-1], "", 422)
	upload := request("POST", "", data, "", 201)
	var font object
	if json.Unmarshal(upload.Body.Bytes(), &font) != nil || font["name"] != family || font["format"] != "ttf" || font["uploaded_by"] != nil {
		t.Fatal(upload.Body)
	}
	request("POST", "", data, "", 409)
	id := "/" + font["id"].(string)
	user = "listener"
	if list := request("GET", "", nil, "", 200); !strings.Contains(list.Body.String(), `"can_manage":false`) {
		t.Fatal(list.Body)
	}
	request("POST", "", data, "", 403)
	request("DELETE", id, nil, "", 403)
	download := request("GET", id+"/file", nil, "", 200)
	etag := download.Header().Get("ETag")
	if !bytes.Equal(download.Body.Bytes(), data) || etag != `"`+font["sha256"].(string)+`"` || download.Header().Get("Content-Type") != "font/ttf" {
		t.Fatal(download.Header())
	}
	request("GET", id+"/file", nil, "W/"+etag, 304)
	user = "owner"
	request("DELETE", id, nil, "", 200)
	request("GET", id+"/file", nil, "", 404)
	if children, err := os.ReadDir(filepath.Join(s.media.Name(), "reader_fonts")); err != nil || len(children) > 0 {
		t.Fatalf("font files retained: %v %v", children, err)
	}
}

func TestBookRecapOnlyUsesFinishedLinesOfCurrentAudio(t *testing.T) {
	s, mux := readerTestServer(t)
	mux.HandleFunc("POST /api/v1/books/{book}/audiobook/recap", s.protected(s.recapBookAudiobook))
	_, err := s.db.Exec(t.Context(), `INSERT INTO book_libraries(id,name) VALUES('shelf','Shelf');
	INSERT INTO book_library_grants(library_id,user_id) VALUES('shelf','owner');
	INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES('book','shelf','Example','[]','','','[]',0);
	INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,source_sha256)
	VALUES('book',0,'audio',0,0,'audio.mp3','audio.mp3',10000,'mp3',1,0,'Opening','current');
	INSERT INTO compute_jobs(id,book_id,chapter_index,status,extra_options_json,result_json,created_at) VALUES
	('current','book',0,'completed','{"sha256":"current","start_file_ms":0,"end_file_ms":10000,"content_mode":"audiobook"}',
	'{"raw":[{"start":0,"end":2,"text":"Opening detail"},{"start":2,"end":4,"text":"Unfinished line"}]}',now()-interval '1 minute'),
	('old','book',0,'completed','{"sha256":"different","start_file_ms":0,"end_file_ms":10000}',
	'{"raw":[{"start":0,"end":1,"text":"Other edition"}]}',now())`)
	if err != nil {
		t.Fatal(err)
	}
	model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		if !bytes.Contains(data, []byte("Opening detail")) || bytes.Contains(data, []byte("Unfinished line")) || bytes.Contains(data, []byte("Other edition")) {
			t.Error("unexpected model evidence")
		}
		writeJSON(w, 200, object{"choices": []object{{"message": object{"role": "assistant", "content": "Recap [1][99]"}}}})
	}))
	defer model.Close()
	post := func(path string, body object) object {
		t.Helper()
		data, _ := json.Marshal(body)
		req := httptest.NewRequest("POST", path, bytes.NewReader(data))
		req.Header.Set("X-Wildstring-Client", "web")
		req.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, req)
		var result object
		if rec.Code != 200 || json.Unmarshal(rec.Body.Bytes(), &result) != nil {
			t.Fatal(rec.Code, rec.Body.String())
		}
		return result
	}
	connection := post("/api/v1/agent/connections", object{"name": "recap", "base_url": model.URL, "model": "local"})
	result := post("/api/v1/books/book/audiobook/recap", object{"connection_id": connection["id"], "chapter_index": 0, "position_ms": 3000})
	passages := result["passages"].([]any)
	if result["summary"] != "Recap" || len(passages) != 1 || passages[0].(map[string]any)["text"] != "Opening detail" {
		t.Fatal(result)
	}
}

func TestReaderImageProtocols(t *testing.T) {
	for protocol, field := range map[string]string{"chat_completions": "image_url", "responses": "input_image", "gemini": "inlineData"} {
		_, body, err := agentModelRequest(modelConnection{modelOptions: modelOptions{Protocol: protocol}, Model: "fixture"}, []object{{"role": "user", "content": "describe", "_jpeg": "aW1hZ2U="}}, nil, false)
		data, _ := json.Marshal(body)
		if err != nil || !bytes.Contains(data, []byte(field)) || !bytes.Contains(data, []byte("aW1hZ2U=")) || !bytes.Contains(data, []byte("describe")) || bytes.Contains(data, []byte("_jpeg")) {
			t.Fatal(protocol, string(data), err)
		}
	}
}
