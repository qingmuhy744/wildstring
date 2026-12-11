package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"path"
	"strings"
)

const driveChangesURL = "https://www.googleapis.com/drive/v3/changes"

func (d *driveService) driveStartCursor(r *http.Request, a driveAccount) (string, error) {
	var response struct {
		Token string `json:"startPageToken"`
	}
	if err := d.driveJSON(r, a, "GET", driveChangesURL+"/startPageToken?spaces=drive", nil, &response); err != nil {
		return "", err
	}
	if response.Token == "" {
		return "", failure(503, "remote_storage_invalid_response")
	}
	return response.Token, nil
}

const driveTreeFields = "id,name,mimeType,size,version,trashed,parents"

type driveTree map[string]driveFile

func (d *driveService) driveChanges(r *http.Request, a driveAccount, cursor string) (string, driveTree, error) {
	page := cursor
	changes := driveTree{}
	seen := map[string]bool{}
	for {
		query := url.Values{"pageToken": {page}, "pageSize": {"1000"}, "spaces": {"drive"}, "fields": {"nextPageToken,newStartPageToken,changes(fileId,removed,file(" + driveTreeFields + "))"}}
		response, err := d.request(r, a, "GET", driveChangesURL+"?"+query.Encode(), nil, "")
		if err != nil {
			return "", nil, err
		}
		if response.StatusCode == 400 || response.StatusCode == 404 || response.StatusCode == 410 {
			response.Body.Close()
			fresh, err := d.driveStartCursor(r, a)
			return fresh, nil, err
		}
		if response.StatusCode != 200 {
			response.Body.Close()
			return "", nil, driveHTTPError(response.StatusCode)
		}
		var body struct {
			Next    string `json:"nextPageToken"`
			Start   string `json:"newStartPageToken"`
			Changes []struct {
				ID      string    `json:"fileId"`
				Removed bool      `json:"removed"`
				File    driveFile `json:"file"`
			} `json:"changes"`
		}
		err = json.NewDecoder(io.LimitReader(response.Body, 4<<20)).Decode(&body)
		response.Body.Close()
		if err != nil {
			return "", nil, failure(503, "remote_storage_invalid_response")
		}
		for _, change := range body.Changes {
			if !driveIDPattern.MatchString(change.ID) || (!change.Removed && change.ID != change.File.ID) {
				return "", nil, failure(503, "remote_storage_invalid_response")
			}
			if change.Removed {
				change.File = driveFile{ID: change.ID, Trashed: true}
			}
			changes[change.ID] = change.File
		}
		if body.Next == "" {
			if body.Start == "" {
				return "", nil, failure(503, "remote_storage_invalid_response")
			}
			return body.Start, changes, nil
		}
		if seen[body.Next] {
			return "", nil, failure(503, "remote_storage_invalid_response")
		}
		seen[body.Next] = true
		page = body.Next
	}
}

func (d *driveService) listDriveTree(r *http.Request, a driveAccount, root string) (driveTree, error) {
	files := driveTree{}
	next := []string{root}
	visited := map[string]bool{root: true}
	for len(next) > 0 {
		parent := next[len(next)-1]
		next = next[:len(next)-1]
		page := ""
		pages := map[string]bool{}
		for {
			query := url.Values{"q": {"'" + parent + "' in parents and trashed=false"}, "pageSize": {"1000"}, "fields": {"nextPageToken,files(" + driveTreeFields + ")"}, "spaces": {"drive"}}
			if page != "" {
				query.Set("pageToken", page)
			}
			var result struct {
				Next  string      `json:"nextPageToken"`
				Files []driveFile `json:"files"`
			}
			if err := d.driveJSON(r, a, "GET", driveFilesURL+"?"+query.Encode(), nil, &result); err != nil {
				return nil, err
			}
			for _, file := range result.Files {
				if !driveIDPattern.MatchString(file.ID) {
					return nil, failure(503, "remote_storage_invalid_response")
				}
				if file.Trashed || visited[file.ID] {
					continue
				}
				visited[file.ID] = true
				if len(file.Parents) == 0 {
					file.Parents = []string{parent}
				}
				files[file.ID] = file
				if file.MIME == driveFolderMIME {
					next = append(next, file.ID)
				}
			}
			if result.Next == "" {
				break
			}
			if pages[result.Next] {
				return nil, failure(503, "remote_storage_invalid_response")
			}
			pages[result.Next] = true
			page = result.Next
		}
	}
	return files, nil
}

func reachableDriveTree(tree driveTree, root string) driveTree {
	children := map[string][]driveFile{}
	for _, file := range tree {
		for _, parent := range file.Parents {
			children[parent] = append(children[parent], file)
		}
	}
	next := []string{root}
	result := driveTree{}
	for len(next) > 0 {
		parent := next[len(next)-1]
		next = next[:len(next)-1]
		for _, file := range children[parent] {
			if file.ID == root || result[file.ID].ID != "" {
				continue
			}
			result[file.ID] = file
			if file.MIME == driveFolderMIME {
				next = append(next, file.ID)
			}
		}
	}
	return result
}

func driveTreePaths(tree driveTree, root string) map[string]string {
	children := map[string][]driveFile{}
	for _, file := range tree {
		for _, parent := range file.Parents {
			children[parent] = append(children[parent], file)
		}
	}
	paths := map[string]string{root: ""}
	queue := []string{root}
	for len(queue) > 0 {
		parent := queue[0]
		queue = queue[1:]
		for _, file := range children[parent] {
			if _, exists := paths[file.ID]; exists {
				continue
			}
			name := strings.ReplaceAll(strings.ReplaceAll(file.Name, "/", "_"), "\\", "_")
			if name == "" || name == "." || name == ".." {
				name = file.ID
			}
			paths[file.ID] = path.Join(paths[parent], name)
			if file.MIME == driveFolderMIME {
				queue = append(queue, file.ID)
			}
		}
	}
	return paths
}

func (d *driveService) reconcileDriveTree(r *http.Request, a driveAccount, root string, cursor *string, previous driveTree) (string, driveTree, bool, error) {
	var next string
	var err error
	if cursor == nil || *cursor == "" || previous == nil {
		next, err = d.driveStartCursor(r, a)
	} else {
		var changed driveTree
		next, changed, err = d.driveChanges(r, a, *cursor)
		if err == nil && changed != nil {
			if len(changed) == 0 {
				return next, previous, true, nil
			}
			if changed[root].Trashed {
				return next, driveTree{}, false, nil
			}
			tree := make(driveTree, len(previous)+len(changed))
			for id, file := range previous {
				tree[id] = file
			}
			for id, file := range changed {
				if id == root || file.Trashed {
					delete(tree, id)
					continue
				}
				if file.Parents == nil {
					file.Parents = previous[id].Parents
				}
				tree[id] = file
			}
			for id, file := range reachableDriveTree(tree, root) {
				if file.MIME == driveFolderMIME && previous[id].ID == "" {
					subtree, err := d.listDriveTree(r, a, id)
					if err != nil {
						return "", nil, false, err
					}
					for child, entry := range subtree {
						tree[child] = entry
					}
				}
			}
			return next, reachableDriveTree(tree, root), false, nil
		}
	}
	if err != nil {
		return "", nil, false, err
	}
	tree, err := d.listDriveTree(r, a, root)
	return next, tree, false, err
}
